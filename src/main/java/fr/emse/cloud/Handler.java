package fr.emse.cloud;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import software.amazon.awssdk.eventnotifications.s3.model.S3EventNotification;
import software.amazon.awssdk.eventnotifications.s3.model.S3EventNotificationRecord;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lambda triggered by SQS (S3 ObjectCreated events on prefix raw/).
 *
 * For each raw CSV (datetime,plc_id,variable,value):
 *  1. aggregate sum / count / min / max per (PLC, variable, day)
 *  2. merge the partial aggregates into DynamoDB (optimistic locking on "version")
 *  3. delete the raw CSV so that cloud storage stays minimal
 *
 * Failed messages are reported individually (ReportBatchItemFailures) so SQS retries
 * only them; after 3 failed attempts they are moved to the dead-letter queue.
 */
public class Handler implements RequestHandler<SQSEvent, SQSBatchResponse> {

    private static final S3Client S3 = S3Client.create();
    private static final DynamoDbClient DDB = DynamoDbClient.create();
    private static final String TABLE =
            System.getenv().getOrDefault("TABLE_NAME", "PlcDailySummary");

    @Override
    public SQSBatchResponse handleRequest(SQSEvent event, Context ctx) {
        List<SQSBatchResponse.BatchItemFailure> failures = new ArrayList<>();
        for (SQSEvent.SQSMessage m : event.getRecords()) {
            try {
                String body = m.getBody();
                if (body.contains("s3:TestEvent")) {
                    continue; // test message sent by S3 when the notification is configured
                }
                S3EventNotification n = S3EventNotification.fromJson(body);
                if (n.getRecords() == null) {
                    continue;
                }
                for (S3EventNotificationRecord r : n.getRecords()) {
                    String bucket = r.getS3().getBucket().getName();
                    String key = URLDecoder.decode(r.getS3().getObject().getKey(), StandardCharsets.UTF_8);
                    processFile(bucket, key, ctx);
                }
            } catch (Exception e) {
                ctx.getLogger().log("FAILED " + m.getMessageId() + ": " + e);
                failures.add(new SQSBatchResponse.BatchItemFailure(m.getMessageId()));
            }
        }
        return new SQSBatchResponse(failures);
    }

    private void processFile(String bucket, String key, Context ctx) {
        String csv;
        try {
            csv = S3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build())
                    .asUtf8String();
        } catch (NoSuchKeyException e) {
            ctx.getLogger().log("Already processed: " + key);
            return;
        }

        // aggregation key = plcId#variable#yyyy-MM-dd  ->  {sum, count, min, max}
        Map<String, double[]> agg = new HashMap<>();
        for (String line : csv.split("\\R")) {
            if (line.isBlank() || line.startsWith("datetime")) {
                continue; // skip header / empty lines
            }
            String[] p = line.split(",");
            if (p.length < 4) {
                continue;
            }
            String date = p[0].trim().substring(0, 10);
            double v = Double.parseDouble(p[3].trim());
            agg.merge(p[1].trim() + "#" + p[2].trim() + "#" + date,
                    new double[]{v, 1, v, v},
                    (a, b) -> new double[]{a[0] + b[0], a[1] + b[1],
                            Math.min(a[2], b[2]), Math.max(a[3], b[3])});
        }

        for (Map.Entry<String, double[]> e : agg.entrySet()) {
            upsert(e.getKey(), e.getValue());
        }

        S3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
        ctx.getLogger().log("Processed " + key + " -> " + agg.size()
                + " aggregates updated, raw file deleted");
    }

    /** Merge one partial aggregate into DynamoDB using optimistic locking. */
    private void upsert(String k, double[] a) {
        String[] parts = k.split("#");
        Map<String, AttributeValue> keyMap = Map.of(
                "pk", s(parts[0] + "#" + parts[1]),
                "date", s(parts[2]));

        for (int attempt = 0; attempt < 10; attempt++) {
            Map<String, AttributeValue> cur = DDB.getItem(GetItemRequest.builder()
                    .tableName(TABLE).key(keyMap).consistentRead(true).build()).item();
            boolean exists = cur != null && !cur.isEmpty();

            double sum = a[0], cnt = a[1], min = a[2], max = a[3], ver = 0;
            if (exists) {
                sum += num(cur, "sum");
                cnt += num(cur, "count");
                min = Math.min(min, num(cur, "min"));
                max = Math.max(max, num(cur, "max"));
                ver = num(cur, "version");
            }

            Map<String, AttributeValue> item = new HashMap<>(keyMap);
            item.put("plcId", s(parts[0]));
            item.put("variable", s(parts[1]));
            item.put("sum", n(sum));
            item.put("count", n(cnt));
            item.put("min", n(min));
            item.put("max", n(max));
            item.put("avg", n(sum / cnt));
            item.put("version", n(ver + 1));

            PutItemRequest.Builder put = PutItemRequest.builder().tableName(TABLE).item(item);
            if (exists) {
                put.conditionExpression("#v = :v")
                        .expressionAttributeNames(Map.of("#v", "version"))
                        .expressionAttributeValues(Map.of(":v", n(ver)));
            } else {
                put.conditionExpression("attribute_not_exists(pk)");
            }

            try {
                DDB.putItem(put.build());
                return;
            } catch (ConditionalCheckFailedException retry) {
                // another invocation updated the same item concurrently: read again and retry
            }
        }
        throw new RuntimeException("Too many concurrent updates for " + k);
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(double v) {
        return AttributeValue.builder().n(Double.toString(v)).build();
    }

    private static double num(Map<String, AttributeValue> m, String f) {
        return Double.parseDouble(m.get(f).n());
    }
}

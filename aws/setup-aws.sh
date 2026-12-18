#!/usr/bin/env bash
# Creates: DynamoDB table, SQS queue + dead-letter queue, S3 -> SQS event notification.
# Usage: BUCKET=plc-raw-taha-2026 bash aws/setup-aws.sh   (bucket must already exist)
set -euo pipefail
REGION=${AWS_REGION:-us-east-1}
BUCKET=${BUCKET:-plc-raw-taha-2026}
TABLE=${TABLE_NAME:-PlcDailySummary}
ACCOUNT=$(aws sts get-caller-identity --query Account --output text)
QUEUE_ARN=arn:aws:sqs:$REGION:$ACCOUNT:plc-raw-queue
DLQ_ARN=arn:aws:sqs:$REGION:$ACCOUNT:plc-raw-dlq

echo "1/4 DynamoDB table $TABLE"
aws dynamodb create-table --region "$REGION" --table-name "$TABLE" \
  --attribute-definitions AttributeName=pk,AttributeType=S AttributeName=date,AttributeType=S \
  --key-schema AttributeName=pk,KeyType=HASH AttributeName=date,KeyType=RANGE \
  --billing-mode PAY_PER_REQUEST >/dev/null 2>&1 || echo "   (already exists)"

echo "2/4 Dead-letter queue"
aws sqs create-queue --region "$REGION" --queue-name plc-raw-dlq >/dev/null

echo "3/4 Main queue (visibility 360 s, redrive after 3 failures, S3 allowed to send)"
python3 - "$QUEUE_ARN" "$DLQ_ARN" "$BUCKET" > /tmp/plc-queue-attrs.json <<'PY'
import json, sys
q, dlq, bucket = sys.argv[1:4]
policy = {"Version": "2012-10-17", "Statement": [{
    "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
    "Action": "sqs:SendMessage", "Resource": q,
    "Condition": {"ArnLike": {"aws:SourceArn": "arn:aws:s3:::" + bucket}}}]}
print(json.dumps({
    "VisibilityTimeout": "360",
    "RedrivePolicy": json.dumps({"deadLetterTargetArn": dlq, "maxReceiveCount": "3"}),
    "Policy": json.dumps(policy)}))
PY
aws sqs create-queue --region "$REGION" --queue-name plc-raw-queue \
  --attributes file:///tmp/plc-queue-attrs.json >/dev/null

echo "4/4 S3 ObjectCreated (prefix raw/) -> SQS"
cat > /tmp/plc-notif.json <<J
{"QueueConfigurations":[{"QueueArn":"$QUEUE_ARN","Events":["s3:ObjectCreated:*"],
 "Filter":{"Key":{"FilterRules":[{"Name":"prefix","Value":"raw/"}]}}}]}
J
aws s3api put-bucket-notification-configuration --bucket "$BUCKET" \
  --notification-configuration file:///tmp/plc-notif.json
echo "Done."

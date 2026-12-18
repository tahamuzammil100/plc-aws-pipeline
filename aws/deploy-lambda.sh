#!/usr/bin/env bash
# Builds the Java Lambda and creates (or updates) it, then connects it to the SQS queue.
# Usage: bash aws/deploy-lambda.sh    (run from the project root)
set -euo pipefail
REGION=${AWS_REGION:-us-east-1}
TABLE=${TABLE_NAME:-PlcDailySummary}
ROLE_NAME=${ROLE_NAME:-LabRole}           # AWS Academy role; use your own role otherwise
ACCOUNT=$(aws sts get-caller-identity --query Account --output text)
JAR=target/plc-summarizer-1.0.jar

mvn -q package

if aws lambda get-function --function-name plc-summarizer --region "$REGION" >/dev/null 2>&1; then
  echo "Updating function code"
  aws lambda update-function-code --function-name plc-summarizer --region "$REGION" \
    --zip-file "fileb://$JAR" >/dev/null
else
  echo "Creating function"
  aws lambda create-function --function-name plc-summarizer --region "$REGION" \
    --runtime java21 --handler fr.emse.cloud.Handler::handleRequest \
    --role "arn:aws:iam::$ACCOUNT:role/$ROLE_NAME" \
    --zip-file "fileb://$JAR" --timeout 60 --memory-size 512 \
    --environment "Variables={TABLE_NAME=$TABLE}" >/dev/null
  aws lambda wait function-active --function-name plc-summarizer --region "$REGION"
  aws lambda create-event-source-mapping --function-name plc-summarizer --region "$REGION" \
    --event-source-arn "arn:aws:sqs:$REGION:$ACCOUNT:plc-raw-queue" \
    --batch-size 10 --function-response-types ReportBatchItemFailures >/dev/null
fi
echo "Done."

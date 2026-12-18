#!/usr/bin/env bash
# Prints the daily summary (avg / min / max per PLC, variable and day) stored in DynamoDB.
aws dynamodb scan --table-name "${TABLE_NAME:-PlcDailySummary}" \
  --query "sort_by(Items,&pk.S)[].[pk.S,date.S,avg.N,min.N,max.N,count.N]" --output table

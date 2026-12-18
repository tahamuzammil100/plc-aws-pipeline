# PLC Data Solution – Daily Summary on AWS

**Group:** Taha Muzammil, Muhammad Talha, Muhammad Awais
**Course:** Cloud Computing – TP Data Solution Provider for Industry (Mines Saint-Étienne)

This project collects data from two virtual industrial controllers (PLCs), sends it to AWS,
and calculates for **each PLC, each variable and each day** the **average, minimum and maximum** value.

---

## 1. How it works (overview)

```
 OpenPLC 1 ─┐  Modbus/TCP                  every 60 s
            ├────────────► Node-RED ──────────────────► Amazon S3 (raw/*.csv)
 OpenPLC 2 ─┘  every 5 s                                     │  "new file" event
                                                             ▼
                                                     Amazon SQS queue ──(3 failures)──► Dead-letter queue
                                                             │
                                                             ▼
                                                 AWS Lambda (Java 21) ─────► Amazon DynamoDB
                                                   └── deletes the CSV        (avg / min / max per day)
```

| Step | Component | What it does |
|---|---|---|
| 1 | **OpenPLC** (2 Docker containers) | Simulated PLCs. Each exposes 6 values (id, voltage, current, power, frequency, status) as Modbus holding registers 0–5. |
| 2 | **Node-RED** | Reads both PLCs every 5 s, collects rows `datetime,plc_id,variable,value`, writes a CSV file every 60 s and uploads it to S3. |
| 3 | **Amazon S3** | Receives the CSV files in `raw/`. Sends an event for every new file. Files are deleted after processing, so storage stays minimal. |
| 4 | **Amazon SQS + DLQ** | Keeps each "new file" message until it is processed. Failed messages are retried; after 3 failures they go to the dead-letter queue → no data is lost. |
| 5 | **AWS Lambda (Java 21)** | Reads the CSV, computes sum / count / min / max per PLC + variable + day, merges it into DynamoDB, then deletes the CSV. |
| 6 | **Amazon DynamoDB** | Table `PlcDailySummary`: one row per PLC, variable and day with `avg`, `min`, `max`, `count`. |

---

## 2. What is in this folder

```
plc-summarizer/
├── README.md                     ← this file
├── pom.xml                       ← Maven build file (Java 21, AWS SDK for Java 2.x)
├── src/main/java/fr/emse/cloud/
│   └── Handler.java              ← the Lambda function
├── aws/
│   ├── setup-aws.sh              ← creates DynamoDB table, SQS queue + DLQ, S3 → SQS event
│   ├── deploy-lambda.sh          ← builds the jar and creates/updates the Lambda + SQS trigger
│   └── show-summary.sh           ← prints the daily summary from DynamoDB
├── openplc/
│   └── plc_program.st            ← PLC program (Structured Text) for PLC1 and PLC2
└── nodered/
    └── flows.json                ← Node-RED flow to import
```

---

## 3. Requirements

| Tool | Version we used | Install (macOS) | Install (Ubuntu) |
|---|---|---|---|
| Docker | Docker Desktop 4.x | download Docker Desktop | see the course appendix (`docker-ce`) |
| Node.js + npm | 22 | `brew install node` | `sudo apt install -y nodejs npm` |
| Java | 21 | `brew install openjdk@21` | `sudo apt install openjdk-21-jdk` |
| Maven | 3.9.5+ | `brew install maven` | `sudo apt install maven` |
| AWS CLI | v2 | `brew install awscli` | see AWS docs |
| OpenPLC Editor | 4.x | download from autonomylogic.com | AppImage from autonomylogic.com |

You also need an **AWS account**. We used **AWS Academy Learner Lab**, region **us-east-1**.

Check everything is installed:
```bash
docker --version && node -v && java -version && mvn -v && aws --version
```

---

## 4. Step-by-step setup

### Step 1 – AWS credentials
- **AWS Academy:** Start Lab → *AWS Details* → *AWS CLI: Show* → copy the whole `[default]` block.
- Paste it into `~/.aws/credentials`, then:
```bash
aws configure set region us-east-1
aws sts get-caller-identity     # should print your account id
```
> AWS Academy credentials expire when the lab session ends (about 4 h). Copy them again after restarting the lab.

### Step 2 – Start the two PLCs (Docker)

**macOS** (container IPs are not reachable from the Mac, so each PLC gets its own local address):
```bash
sudo ifconfig lo0 alias 127.0.0.2          # repeat after every reboot

docker run -d --name plc1 -p 127.0.0.1:8443:8443 -p 127.0.0.1:502:502 \
  --cap-add=SYS_NICE --cap-add=SYS_RESOURCE -v plc1-data:/var/run/runtime \
  ghcr.io/autonomy-logic/openplc-runtime:latest

docker run -d --name plc2 -p 127.0.0.2:8443:8443 -p 127.0.0.2:502:502 \
  --cap-add=SYS_NICE --cap-add=SYS_RESOURCE -v plc2-data:/var/run/runtime \
  ghcr.io/autonomy-logic/openplc-runtime:latest
```

**Ubuntu:** run the same two commands **without** the `127.0.0.x:` prefixes and without the
`ifconfig` line (use different host ports for plc2, e.g. `-p 8444:8443`), then find each
container IP with `docker network inspect bridge`.

Later sessions only need: `docker start plc1 plc2`

### Step 3 – Program the PLCs (OpenPLC Editor)
Do this once for each PLC:
1. **File → New Project** → *PLC Project*, language *Structured Text*, cycle time `T#20ms`.
2. Open **Programs → main**, click `</>` and paste the code from `openplc/plc_program.st`
   (variables in the top area, program in the bottom area). Use `id := 1` for PLC1 and `id := 2` for PLC2.
3. **+ → Server**: protocol *Modbus/TCP*, enable it, interface *All interfaces*, port `502`.
   In **Buffer Mapping**, set **%QW = 6** (otherwise compilation fails with "no producer for %QW").
4. **Device → Configuration**: device *OpenPLC Runtime v4*, IP `127.0.0.1` (PLC1) or `127.0.0.2` (PLC2) → **Connect**
   (first time: create a username/password).
5. Left bar: **⬇ → Build and upload**, then **▶ Run**. Status must show **RUNNING**.

Check both PLCs answer:
```bash
nc -vz 127.0.0.1 502 && nc -vz 127.0.0.2 502
```

### Step 4 – Create the AWS resources
Bucket names are global, so **choose your own bucket name**:
```bash
export BUCKET=plc-raw-<your-name>-2026
aws s3 mb s3://$BUCKET --region us-east-1
bash aws/setup-aws.sh          # DynamoDB table + SQS queue + DLQ + S3 event
```
Expected output ends with `Done.`

### Step 5 – Build and deploy the Lambda
```bash
bash aws/deploy-lambda.sh      # runs "mvn package", creates the Lambda and the SQS trigger
```
- Uses the IAM role `LabRole` (AWS Academy). On a normal account: `ROLE_NAME=<your-role> bash aws/deploy-lambda.sh`
  (the role needs S3 Get/Delete, SQS Receive/Delete, DynamoDB Get/Put, CloudWatch Logs).
- Settings: Java 21, 512 MB, 60 s timeout, SQS batch size 10.

### Step 6 – Run Node-RED
```bash
npm install -g node-red
export AWS_REGION=us-east-1
node-red                       # open http://localhost:1880
```
1. **☰ → Manage palette → Install**: `node-red-contrib-modbus`, `@flowfuse/node-red-dashboard`, `node-red-contrib-aws-s3`.
2. **☰ → Import** → select `nodered/flows.json` → Import.
3. Double-click the **S3 node**:
   - AWS config → ✏️ → tick **Use IAM Role for authentication** (uses `~/.aws/credentials`, including the Academy session token), region `us-east-1`.
   - Bucket → your bucket name.
4. If your PLC addresses are different (Ubuntu), double-click **Read PLC1 / Read PLC2** → server → change the host.
5. Click **Deploy**. After ~30 s, "To CSV rows" shows *N rows buffered*; every 60 s a file is uploaded.

---

## 5. Check that it works

```bash
aws logs tail /aws/lambda/plc-summarizer --since 10m   # "Processed raw/... raw file deleted"
bash aws/show-summary.sh                               # the daily summary
aws s3 ls s3://$BUCKET/raw/                            # stays (almost) empty
```

Example of `show-summary.sh` output:
```
| PLC1#voltage | 2026-12-18 | 119.96 | 115 | 125 | 275 |
| PLC2#voltage | 2026-12-18 | 223.02 | 220 | 226 | 576 |
  (variable)       (day)       avg    min   max  samples
```

---

## 6. Troubleshooting

| Problem | Fix |
|---|---|
| Node-RED "Error: port in use" | Node-RED is already running: `pkill -f node-red`, then start again. |
| Read PLC nodes show "retrying" / no rows buffered | PLC not running: Editor → Connect → ▶ Run. On macOS check `sudo ifconfig lo0 alias 127.0.0.2` after reboot. |
| OpenPLC: "Compilation aborted: located variables have no producer" | Modbus server → Buffer Mapping → set `%QW` to `6`. |
| Nothing arrives in S3 | Debug panel paused? Credentials expired? Restart Node-RED after updating `~/.aws/credentials`. |
| Lambda not called | Files uploaded **before** `setup-aws.sh` produce no event – only new files are processed. |
| `ExpiredToken` errors | AWS Academy session ended: Start Lab, copy new credentials. |
| Rows called `PLC0#...` | Readings taken while a PLC was restarting (id = 0). Delete them with `aws dynamodb delete-item`. |

---

## 7. Clean up (delete everything)
```bash
aws lambda delete-function --function-name plc-summarizer
aws sqs delete-queue --queue-url $(aws sqs get-queue-url --queue-name plc-raw-queue --query QueueUrl --output text)
aws sqs delete-queue --queue-url $(aws sqs get-queue-url --queue-name plc-raw-dlq --query QueueUrl --output text)
aws dynamodb delete-table --table-name PlcDailySummary
aws s3 rb s3://$BUCKET --force
docker rm -f plc1 plc2
```

---


# Runbook

## Build

```bash
mvn -T 1C test
```

## Run Without Kafka

Use this for fast local demos and unit-test-friendly behavior:

```bash
mvn -pl payment-service spring-boot:run
mvn -pl transaction-ledger spring-boot:run
```

## Retry Payment Submission Safely

Clients may attach an optional bounded retry key:

```bash
curl -X POST http://localhost:8081/api/payments \
  -H "Idempotency-Key: demo-payment-001" \
  -H "Content-Type: application/json" \
  -d "{\"payerVpa\":\"alice@upi\",\"payeeVpa\":\"merchant@upi\",\"amount\":249.50,\"currency\":\"INR\",\"channel\":\"MOBILE\"}"
```

Keys must contain 1 to 128 visible ASCII characters. After the first keyed request
returns `202`, repeat the same normalized request with that key to receive the
original decision without another event or metric increment. Different payment
details for that key return `409 IDEMPOTENCY_CONFLICT`. The cache retains the
original response and SHA-256 hashes of the key and request fingerprint; the raw key
is not retained. Cache state resets on process restart and is not a replacement for
the planned database-backed implementation. A synchronous publication failure
before the initial `202` is not cached as successful.

| Setting | Environment variable | Default | Behavior |
| --- | --- | ---: | --- |
| Maximum retained keys | `UPI_IDEMPOTENCY_MAX_ENTRIES` | `10000` | Evicts successful cached responses when capacity is exceeded. |
| Retention from initial write | `UPI_IDEMPOTENCY_RETENTION` | `24h` | Expiry is write-based; equivalent replay does not extend it. |

Both settings must be positive. An expired or evicted key is treated as a new
submission. For example, set a smaller local-demo window before startup:

```powershell
$env:UPI_IDEMPOTENCY_MAX_ENTRIES = "250"
$env:UPI_IDEMPOTENCY_RETENTION = "45m"
mvn -pl payment-service spring-boot:run
```

## Handle Immediate Publication Failure

If the configured event publisher throws during invocation, payment submission
returns `503 EVENT_PUBLICATION_FAILED` with the fixed message `Payment event
publication is temporarily unavailable.` No local payment lookup, decision metric,
or idempotency success is committed, so a keyed client may retry.

This is a local synchronous boundary only. The Kafka publisher does not wait for
broker acknowledgement, and a publisher that throws after an external side effect
may still have delivered the event. Use broker monitoring and the planned durable
outbox for asynchronous delivery recovery; do not infer non-delivery from the `503`.

## Configure Fraud Thresholds

The payment service uses these defaults:

| Setting | Environment variable | Default | Boundary behavior |
| --- | --- | ---: | --- |
| Review amount | `UPI_FRAUD_REVIEW_THRESHOLD` | `50000.00` | Amounts greater than or equal to this value enter review. |
| Block amount | `UPI_FRAUD_BLOCK_THRESHOLD` | `200000.00` | Amounts greater than or equal to this value are rejected. |

Both values must be positive, and review must remain lower than block. The
service fails startup if that policy is invalid. Set the values before starting
the payment service, for example:

```powershell
$env:UPI_FRAUD_REVIEW_THRESHOLD = "25000.00"
$env:UPI_FRAUD_BLOCK_THRESHOLD = "100000.00"
mvn -pl payment-service spring-boot:run
```

## Run With Kafka Profile

Start Kafka:

```bash
docker compose up -d kafka
```

Local Spring Boot runs use `localhost:29092`; Docker Compose services use `kafka:9092`.

Run both services with the Kafka profile:

```bash
mvn -pl payment-service spring-boot:run -Dspring-boot.run.profiles=kafka
mvn -pl transaction-ledger spring-boot:run -Dspring-boot.run.profiles=kafka
```

## Verify a Payment-to-Ledger Trace

Use the same authorized Kafka broker for the payment service and ledger.
Start both with the `kafka,tracing` profiles and point
`UPI_OTLP_TRACES_ENDPOINT` on both services to the same OTLP HTTP endpoint
ending in `/v1/traces`.

Submit a synthetic payment. Replace the loopback URLs if your development
services listen elsewhere.

```powershell
$paymentBase = 'http://127.0.0.1:8081'
$ledgerBase = 'http://127.0.0.1:8082'
$traceId = [guid]::NewGuid().ToString('N')
$clientSpanId = [guid]::NewGuid().ToString('N').Substring(0, 16)
$headers = @{
    'Idempotency-Key' = "trace-smoke-$traceId"
    traceparent = "00-$traceId-$clientSpanId-01"
}
$body = @{
    payerVpa = 'alice@upi'
    payeeVpa = 'merchant@upi'
    amount = 249.50
    currency = 'INR'
    channel = 'MOBILE'
} | ConvertTo-Json
$payment = Invoke-RestMethod -Method Post -Uri "$paymentBase/api/payments" `
    -ContentType 'application/json' -Headers $headers -Body $body
$payment
$traceId
```

Confirm the payment is `ACCEPTED`. Allow the Kafka event to reach the ledger,
then look up the same payment ID. The response should also show `ACCEPTED`
and match the submitted amount.

```powershell
Invoke-RestMethod -Uri "$ledgerBase/api/ledger/$($payment.paymentId)"
```

Find `$traceId` in the trace backend.

1. The `payment-service` HTTP server span begins the request branch. Its parent ID matches `$clientSpanId` if the backend displays it. The synthetic client span exists only in the request header.
2. The payment Kafka producer span descends from the HTTP server span.
3. The `transaction-ledger` Kafka consumer span names the producer span as its parent.
4. The Kafka span attributes omit the payment ID, VPAs, and amount.

Record the trace ID, payment and ledger results, and producer and consumer
span IDs. The local smoke check uses embedded Kafka and a loopback OTLP
receiver. Run the checks against the live backend to qualify collector delivery.

## Run With JWT Security

The default profile remains permit-all. Secure mode protects only payment submission;
payment lookup, health, and info endpoints remain public.

Set a Base64-encoded HS256 key of at least 32 decoded bytes, then start the payment
service with the `secure` profile:

```powershell
$jwtKeyBytes = [byte[]]::new(32)
[System.Security.Cryptography.RandomNumberGenerator]::Fill($jwtKeyBytes)
$env:PAYMENT_JWT_SECRET = [Convert]::ToBase64String($jwtKeyBytes)
mvn -pl payment-service spring-boot:run "-Dspring-boot.run.profiles=secure"
```

Clients must send a bearer JWT containing `payment.write` in its `scope` claim.
Missing or invalid tokens return the structured `UNAUTHORIZED` `401`; authenticated
tokens without the scope return the structured `FORBIDDEN` `403`. Both responses
retain `WWW-Authenticate` and use fixed safe JSON messages that do not echo token
or decoder details. The challenge header can still include standard Bearer protocol
error metadata. Use `secure,kafka` when both profiles are required.

## Prometheus Metrics

After starting the services, inspect their Prometheus endpoints:

```bash
curl http://localhost:8081/actuator/prometheus
curl http://localhost:8082/actuator/prometheus
```

| Metric | Meaning |
| --- | --- |
| `upi_payment_decisions_total{status="..."}` | New payment decisions evaluated by the fraud engine; equivalent keyed retries do not increment it |
| `upi_payment_publications_total{outcome="..."}` | Publisher invocations with fixed `success` or `failure` outcomes; this is not broker-acknowledgement evidence |
| `upi_payment_publication_acknowledgements_total{outcome="..."}` | Kafka send futures completed with fixed `success` or `failure` outcomes; this is not consumer or exactly-once evidence |
| `upi_ledger_records_total{status="..."}` | First-time ledger entries; replayed payment IDs retain the successfully recorded entry and do not increment the counter |

Custom labels are bounded: `status` uses `accepted`, `review`, or `rejected`, and
publication `outcome` uses `success` or `failure`. Payment IDs, VPAs, amounts,
currencies, channels, decision codes, request identifiers, and broker diagnostics
are deliberately excluded from labels. Publication success records a returned
publisher invocation. Acknowledgement success records a successfully completed
Kafka send future and does not prove ledger consumption or durable delivery. The
acknowledgement series remain zero when the `kafka` profile is inactive.

Each service's counters reset when that service restarts. An external Prometheus
server can retain historical samples across restarts. The ledger counter measures
unique payment IDs accepted by the current in-memory process; its entries also reset
when the ledger service restarts.

## Build Docs

```bash
pip install -r docs/requirements.txt
mkdocs build --strict
```

## Useful Endpoints

| Endpoint | Description |
| --- | --- |
| `GET /actuator/health` | Service health |
| `GET /actuator/prometheus` | Prometheus metrics; public in the default and secure profiles |
| `POST /api/payments` | Submit payment command; requires `payment.write` in secure mode |
| `GET /api/payments/{paymentId}` | Inspect payment decision |
| `GET /api/ledger` | List ledger entries |
| `GET /api/ledger/{paymentId}` | Inspect ledger entry |

# Architecture

The first release keeps local demos simple while still modeling the production shape: a command API evaluates fraud rules, emits a payment event, and a ledger service records the decision.

```mermaid
flowchart LR
  Client["Client or test harness"] --> PaymentAPI["Payment Service REST API"]
  PaymentAPI --> Fraud["Fraud Rules Engine"]
  Fraud --> Decision{"Decision"}
  Decision -->|"APPROVED"| Accepted["PaymentEvent ACCEPTED"]
  Decision -->|"REVIEW"| Review["PaymentEvent REVIEW"]
  Decision -->|"BLOCKED"| Rejected["PaymentEvent REJECTED"]
  Accepted --> Kafka["Kafka topic: payment-events"]
  Review --> Kafka
  Rejected --> Kafka
  Kafka --> Ledger["Transaction Ledger Service"]
  Ledger --> Audit["Ledger query API"]
```

## Service Responsibilities

| Component | Responsibility |
| --- | --- |
| `shared-events` | Versioned command and event records shared by services |
| `fraud-engine` | Pure Java fraud rules with fast unit tests |
| `payment-service` | REST API with optional retry idempotency and fraud decisions |
| `transaction-ledger` | Retains the first successfully recorded event per payment ID and exposes ledger lookups |

The ledger handles at-least-once delivery by treating `paymentId` as its idempotency
key. Kafka and direct HTTP replays retain the successfully recorded immutable entry
and its recording time.

## Fraud Decision Flow

```mermaid
sequenceDiagram
  participant C as Client
  participant P as Payment Service
  participant F as Fraud Engine
  participant K as Kafka/Event Publisher
  participant L as Ledger

  C->>P: POST /api/payments (optional Idempotency-Key)
  P->>P: hash key and normalized request fingerprint
  P->>F: evaluate PaymentCommand
  F-->>P: APPROVED, REVIEW, or BLOCKED
  P->>K: publish PaymentEvent
  K-->>L: consume PaymentEvent
  C-->>P: paymentId and decision
```

For a key's first successful submission, the payment service stores only the
SHA-256 key and request-fingerprint hashes with the response. Equivalent retries
return that response before fraud evaluation or event publication; conflicting key
reuse returns a fixed `409`. This protection is local to one process until the
PostgreSQL persistence milestone.

The replay cache is bounded and expires entries from their initial successful
write; cache hits do not extend retention. Capacity eviction, expiry, or process
restart makes a later use of that key a new submission.

The payment service invokes its publisher before committing the local lookup entry
and decision metric. An immediate publisher exception returns a fixed `503` and
leaves no local idempotency success, allowing a keyed retry. Kafka acknowledgement is
asynchronous, so this boundary is not a durable-delivery or non-delivery guarantee;
that still requires an outbox.

With the `kafka` profile, the publisher observes the `KafkaTemplate.send` future
without blocking the `202` response. Its bounded acknowledgement metric records
future completion as `success` or `failure`; it does not imply ledger consumption,
retry, durable recovery, or exactly-once delivery.

The Kafka producer failure log includes the exception type. It omits the
payment record key, payload, and broker exception message.

### Kafka tracing

The payment service's optional `tracing` profile enables OpenTelemetry and
Kafka producer observation. Start it with `kafka,tracing` to propagate W3C
`traceparent` headers on payment events. The profile disables baggage
propagation. The regular payment-service profiles keep tracing and OTLP export
off.

Set `UPI_OTLP_TRACES_ENDPOINT` to an authorized OTLP HTTP trace endpoint.
It defaults to `http://127.0.0.1:4318/v1/traces`. Set
`UPI_TRACE_SAMPLING_PROBABILITY` between 0 and 1 to control sampling. It
defaults to 0.1.

The payment service test runs with embedded Kafka and decodes the producer's
OTLP protobuf request at a loopback HTTP receiver. It checks the service
name and matches the exported producer span to the Kafka header and its
parent trace. The span omits the payment ID, VPAs and amount.

The ledger also supports `kafka,tracing`. Its listener extracts the W3C trace
context and creates a child consumer span. Both services use the same OTLP
endpoint and sampling settings described above. The embedded Kafka ledger test
starts with a synthetic incoming `traceparent` and verifies the ledger entry.
A loopback HTTP receiver decodes the ledger's OTLP protobuf request to
`/v1/traces` and checks the service name, consumer span, remote parent and
absence of payment details in the span attributes.

A local smoke check runs both services together against embedded Kafka. A
loopback receiver verifies that the HTTP server, Kafka producer, and ledger
consumer spans belong to the same trace, with the producer as the consumer's
parent. Delivery to a live collector remains open. Follow the
[payment-to-ledger trace check](runbook.md#verify-a-payment-to-ledger-trace)
to verify an authorized development environment.

## Profiles

| Profile | Behavior |
| --- | --- |
| Default | Uses in-memory publishing so tests and demos do not require Kafka |
| `kafka` | Publishes and consumes `PaymentEvent` messages through Kafka |
| `secure` | Requires an HS256 JWT with `payment.write` for payment submission while keeping payment reads and health/info public |

## Security Boundary

Security is deliberately opt-in so the original local and test workflow does not
change. In the `secure` profile, the payment service runs as a stateless OAuth2
resource server. It validates JWT signatures with a Base64 key provided through the
runtime environment, maps the standard `scope` claim to Spring Security authorities,
and checks `SCOPE_payment.write` before the controller handles `POST /api/payments`.

This symmetric-key decoder is a self-contained lab profile, not an identity-provider
integration. A production deployment should use managed key distribution and add
issuer and audience validation.


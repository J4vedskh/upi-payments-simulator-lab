# Roadmap

The rolling branch `codex/daily-progress` is intended to make one real improvement per automation run.

## Completed

- [x] Add an opt-in JWT-secured payment submission profile while preserving the default local behavior.
- [x] Add validated configurable review and block amount thresholds while preserving the existing defaults.
- [x] Add bounded Prometheus counters for payment decisions and first-time ledger entries.
- [x] Align the OpenAPI contract with internal ledger ingestion and profile-aware payment authentication.
- [x] Return a stable structured error for unreadable direct-ledger event requests.
- [x] Standardize structured unsupported-media errors across both JSON write endpoints.
- [x] Return a stable structured error for unreadable payment-submission bodies.
- [x] Standardize safe structured secure-profile authentication and authorization errors.
- [x] Reject undeclared fields on both HTTP JSON write contracts.
- [x] Stabilize public payment and ledger lookup `404` errors.
- [x] Align the payment request OpenAPI schema with runtime nonblank validation.
- [x] Make ledger ingestion idempotent by payment ID while retaining the first successfully recorded entry.
- [x] Add optional hashed payment-submission idempotency with safe conflict handling.
- [x] Bound payment idempotency retention by configurable capacity and write-time expiry.
- [x] Fail synchronous payment-event publication safely before local success is committed.
- [x] Expose bounded synchronous publication invocation outcome metrics.
- [x] Observe asynchronous Kafka send acknowledgements with bounded outcome metrics.
- [x] Render the versioned OpenAPI contract through a read-only GitHub Pages explorer.
- [x] Verify Kafka-to-ledger consumption and replay with an embedded broker in Maven tests.
- [x] Verify payment submission publishes a ledger-readable event and records broker acknowledgement using embedded Kafka.
- [x] Add opt-in payment producer tracing and verify OpenTelemetry trace context propagation into Kafka.
- [x] Verify that the ledger continues incoming W3C trace context when consuming a payment event.
- [x] Verify that the ledger exports its Kafka consumer span in an OTLP HTTP protobuf request.
- [x] Verify that the payment service exports its Kafka producer span in an OTLP HTTP protobuf request.
- [x] Verify the shared HTTP-to-ledger trace locally and document the live acceptance check.

## Near-Term Improvements

| Priority | Improvement | Why It Matters |
| --- | --- | --- |
| P1 | Add PostgreSQL persistence for payments and ledger entries | Makes the simulator closer to real payment platforms |
| P1 | Add Testcontainers for Kafka integration tests | Verifies the event path beyond unit tests |
| P2 | Verify payment and ledger trace delivery to a live OTLP collector | Confirms that both services appear in the same collected trace |
| P3 | Add Helm chart and Minikube walkthrough | Strengthens platform engineering presentation |

## Automation Rules

- Make one coherent, reviewable improvement per run.
- Commit only meaningful changes.
- Run relevant checks before committing.
- Keep the rolling PR updated instead of opening many small PRs.
- Report the commit hash, PR link, and verification result.


# Tomato Live Phase 4 report

## Baseline and scope

The workspace started on `main` at `7a44740` (`Implement actor authentication, order lifecycle and idempotency`), tracking `origin/main`. Git status and the index were clean. The prior 34 automated test results and 16/16 manual Postman checks were the supplied Phase 3 checkpoint. The existing application uses Java 21, Maven Wrapper, Spring Boot 4.2.1, Spring Security, PostgreSQL, Redis, Flyway, and Docker Desktop's `desktop-linux` context.

Phase 4 adds the required mock provider webhook and gates restaurant acceptance on a committed, verified payment. The evaluator contract supplies the route, signature and body shape, and deployment secret. The success body, conflict semantics and handling of late events are local decisions.

## Webhook and verification

`POST /api/payments/webhook` accepts `application/json`. The only payment event in scope is `payment.succeeded`. The request has event `id`, `type`, and `data` containing UUID `order_id` and a numeric `amount`. A verified payment and an equivalent retry each return HTTP 200 with `{"status":"verified"}`. On receipt, the order stays in its current lifecycle state.

Spring Security permits the exact webhook POST at the JWT filter boundary. The webhook controller reads at most 16 KiB of raw input plus one byte to detect overflow. It verifies the signature before parsing or validating JSON. Exactly one `X-Signature` value is required, in `t=<unix_seconds>,v1=<64 hexadecimal characters>` form. Timestamps use canonical nonnegative decimal notation. The verifier assembles the timestamp and dot in UTF-8, uses the original body bytes as the remainder, and runs Java's `Mac` with `HmacSHA256` and a UTF-8 secret. It compares the expected and supplied 32-byte digests using `MessageDigest.isEqual`. JSON whitespace and line endings are part of the signed message. [Java 21 Mac](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/javax/crypto/Mac.html) · [Java 21 digest comparison](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/security/MessageDigest.html#isEqual(byte%5B%5D,byte%5B%5D))

| Environment variable | Behavior |
| --- | --- |
| `TOMATO_PAYMENT_WEBHOOK_SECRET` | Exact UTF-8 key. Inject the organizer's supplied secret only on the evaluation deployment. An unset, empty or whitespace-only value leaves the app and its health endpoints available and the webhook responds 503. |
| `TOMATO_PAYMENT_WEBHOOK_TOLERANCE_SECONDS` | Defaults to 300. Accepts 1 through 86,400 seconds. The tolerance is symmetric and inclusive for past and future timestamps. An invalid configured value fails startup. |

Timestamp freshness applies even to replays. A legitimate retry after the window can carry the same event fields with a freshly signed timestamp. Deduplication applies for the lifetime of the committed payment record.

## Persistence and transaction boundaries

`V4__create_verified_payments.sql` creates `tomato.verified_payments` with `order_id` as primary key and foreign key to `tomato.orders`, a unique and format-checked `event_id`, a positive `numeric(12,2)` amount, and a database-generated `verified_at`. The two unique constraints provide indexed lookups on both keys. A row represents a verified successful payment. There is no paid flag on the order. V4 leaves V1–V3 and existing actors and orders intact. Previously accepted or ready orders keep their lifecycle state and have no verified payment unless one was recorded under Phase 4. They can use the existing valid transitions and same-state retries. A new webhook for an order already beyond `PLACED` receives a conflict.

The signature and payload checks run before the database transaction. The processing transaction uses `READ COMMITTED`. It can acknowledge a previously committed event with the same order and amount immediately. A new payment acquires the same pessimistic write lock as status updates, then checks for an order payment, verifies that the order is still `PLACED`, and compares the event amount numerically against the authoritative total. JDBC and JPA share the transaction. The insert uses `ON CONFLICT DO NOTHING`. The post-conflict read classifies the committed winner by event ID or order ID. The uniqueness constraints prevent a second successful record even when different order rows are locked by simultaneous claims on one event ID. The code keeps at most one order row lock per request. [PostgreSQL transaction isolation](https://www.postgresql.org/docs/17/transaction-iso.html)

- Two deliveries of the same event produce one row. Replays may differ in JSON whitespace and decimal scale, with the same validated event ID, order ID and numeric amount.
- Two distinct event IDs for one order result in one verified payment and an already-paid conflict.
- Restaurant acceptance checks for a payment while holding the order lock, after role, ownership and transition checks. It either observes the committed payment or returns 409. A retry after payment can succeed.
- Cancellation keeps the existing rules. If it commits first, the webhook rejects a new payment. If verification commits first, cancellation can still succeed under those rules and the historical payment row is retained.
- A transaction rollback releases both uniqueness claims. A payment whose commit failed is absent from the acceptance query, and retry can still succeed.

## Errors

Errors use the shared `{status, code, message, path, violations}` format.

| HTTP | Code | Condition |
| --- | --- | --- |
| 400 | `INVALID_PAYMENT_EVENT` | Malformed JSON, missing fields, bad order UUID, invalid event ID, or invalid amount. IDs use 1–128 ASCII letters, digits, or characters from `._:-`; amounts are positive with at most 10 integer digits and two decimal places. |
| 400 | `UNSUPPORTED_PAYMENT_EVENT` | Structurally valid event with an unsupported type |
| 401 | `INVALID_PAYMENT_SIGNATURE` | Missing, malformed, duplicate, or nonmatching signature header |
| 401 | `PAYMENT_TIMESTAMP_OUT_OF_RANGE` | Parsed timestamp fell outside the configured window |
| 404 | `NOT_FOUND` | Referenced order does not exist |
| 409 | `ORDER_NOT_PAYABLE` | A new payment targeted an order outside `PLACED` |
| 409 | `PAYMENT_AMOUNT_MISMATCH` | The amount differs from the authoritative total |
| 409 | `PAYMENT_EVENT_CONFLICT` | One event ID was used with different payment details |
| 409 | `ORDER_ALREADY_PAID` | A different event targeted an order with a verified payment |
| 409 | `ORDER_PAYMENT_REQUIRED` | An authorized restaurant tried to accept an unpaid order |
| 413 | `PAYMENT_PAYLOAD_TOO_LARGE` | Request body exceeds 16 KiB |
| 503 | `PAYMENT_WEBHOOK_UNCONFIGURED` | The server has no configured webhook key |

## Files created and modified

| File | Purpose |
| --- | --- |
| `src/main/resources/db/migration/V4__create_verified_payments.sql` | Durable successful payment and uniqueness constraints |
| `src/main/java/com/tomato/live/payment/PaymentWebhookController.java`, `PaymentWebhookEvent.java` | Bounded raw HTTP input, payload validation, and OpenAPI |
| `src/main/java/com/tomato/live/payment/WebhookSignatureVerifier.java` | Signature and timestamp verification |
| `src/main/java/com/tomato/live/payment/PaymentService.java`, `VerifiedPaymentRepository.java` | Transactional processing and exact PostgreSQL lookups and insertion |
| `src/main/java/com/tomato/live/order/OrderService.java`, `OrderController.java` | Shared order lock and acceptance gate |
| `src/main/java/com/tomato/live/auth/SecurityConfiguration.java` | Public access to the exact webhook method and path |
| `src/main/resources/application.yml`, `compose.yaml`, `.env.example` | Runtime configuration with an empty secret by default |
| `src/test/java/com/tomato/live/payment/PaymentIT.java`, `WebhookSignatureVerifierTest.java` | HTTP, migration, security, persistence, and concurrent behavior |
| `src/test/java/com/tomato/live/testing/TestWebhook.java`, `src/test/java/com/tomato/live/order/OrderIT.java` | Signed HTTP fixtures for the order lifecycle tests |
| `src/test/java/com/tomato/live/InfrastructureIT.java`, `Phase2IT.java` | Missing key fails closed and V4 migration regression checks |
| `README.md`, `docs/phase-3-postman.md`, `docs/phase-4-postman.md`, `docs/phase-4-report.md` | Current docs, manual verification, and evidence |

## Verification

Final verification ran on 23 December 2026 with Temurin 21.0.12.1, Docker Desktop Linux 29.10.2, and Testcontainers on isolated PostgreSQL 17 and Redis 7.4. The complete Maven run finished with `BUILD SUCCESS`. Surefire passed 8 tests and Failsafe passed 43, for **51 total, 0 failures, 0 errors, and 0 skipped**.

```powershell
$env:JAVA_HOME = 'C:\Users\Oggy\.jdks\temurin-21.0.12.1'
$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine'
.\mvnw.cmd -o -B -ntp verify
docker --context desktop-linux compose --project-name tomato-phase4-verify --env-file .env.example config --quiet
docker --context desktop-linux compose --project-name tomato-phase4-verify --env-file .env.example build app
git diff --check
```

| Check | Observed result |
| --- | --- |
| Signature and validation | Four verifier unit tests and the HTTP suite covered valid raw bytes, UTF-8 and whitespace, modified bodies, wrong secrets, invalid and ambiguous headers, timestamp boundaries and expiry, missing configuration, invalid event fields, unsupported types, an absent order, and mismatched totals. Rejected requests left the tested orders unpaid. |
| Phase 1–3 regression | 7 infrastructure, 13 actor/JWT, and 11 order integration tests passed, along with the prior JWT and lifecycle unit tests. Existing order acceptance tests now arrange payment through the real signed webhook. Their ownership, lifecycle, repeat and concurrency assertions still run. |
| Clean migration and upgrade | The clean app applied V1 through V4. The upgrade suite initialized V3 with a customer and orders in ACCEPTED and READY, then applied V4. Both orders retained their status and had zero payment rows. A Git diff verified V1–V3 are unchanged. |
| Payment persistence | The payment integration suite passed all 12 tests. A valid webhook recorded the exact decimal while the order stayed PLACED. Equivalent event replay retained one row after restart. Conflicting content and a different event for a paid order returned 409. |
| Concurrent delivery | The race tests held a PostgreSQL table or order row lock until `pg_stat_activity` saw both requests waiting. Duplicates both returned 200 with one row. Distinct events for the same order, and one event ID presented for two orders, each produced one success and one conflict with one row. |
| Concurrent lifecycle operations | The payment/acceptance race reached ACCEPTED only with a committed verified payment. The payment/cancellation race matched the persisted cancellation policy. The suite separately forced cancellation before a new webhook and verified zero payment rows. |
| Commit failure | A temporary deferred constraint trigger raised an exception during commit in disposable PostgreSQL. The request returned the expected 500, no payment row survived, and acceptance returned 409. Removing the trigger and retrying the same signed event produced one verified payment. |
| Packaging and environment | Compose configuration validated and the final Linux application image built under the isolated `tomato-phase4-verify` project name. Only Testcontainers started application dependencies for runtime qualification. The active development Compose stack and its volume were outside those runs. |
| Manual guide | The guide's signer ran on Windows PowerShell 5.1.26100.10248. Independently recomputing the digest from the generated file confirmed the header matched the exact bytes. Postman UI qualification and the external evaluator remain pending. |

The working tree contains Phase 4 changes and the Git index is empty. [Payment integration results](../target/failsafe-reports/com.tomato.live.payment.PaymentIT.txt) · [Signature unit results](../target/surefire-reports/com.tomato.live.payment.WebhookSignatureVerifierTest.txt)

## Operational limits and next review

Use a distinct secret for any real provider integration. HTTPS and secret distribution belong to deployment configuration. The shared key authenticates webhooks only while held by the sender and verifier. The mock evaluation key is intentionally supplied to the evaluator. Verification performs no fund transfers or refunds. In particular, retaining a verified payment on a cancelled order is an audit decision. Payment state represents confirmed intake and remains separate from cancellation and settlement.

The Phase 4 guide includes the manual qualification sequence and a PowerShell 5.1 signer. Recommended commit message is `Verify signed payment webhooks and gate order acceptance`. [Manual Postman guide](phase-4-postman.md)

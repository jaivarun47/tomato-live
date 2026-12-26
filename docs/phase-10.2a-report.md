# Phase 10.2A isolated demo backend

Phase 10.2A establishes a second execution realm for the backend-only demonstration workflow. The development branch is `phase-10.2` and the rollback baseline is `898cd626ad23f716ea30d4a0eae4f7956a68c19d`.

## Architecture and boundaries

- `DemoMigration` starts a separate Flyway migration from `classpath:db/demo-migration` when the demo backend is enabled. It uses the same boot-managed data source. The legacy Flyway configuration and migrations V1–V5 remain in place. The demo history lives in `tomato_demo.flyway_schema_history`. Demo V1 creates admission, sessions and execution scopes. V2 adds the scoped business tables and foreign keys.
- `DemoJwtTokens` uses a separate issuer, audience and key configuration. Its validator checks the signed subject, persisted session expiry, scope and actor role. The ordered demo security chain serves `/api/demo/**`. The legacy chain denies that namespace if the demo chain is absent. The private `issue-admin` path and legacy bearer decoder retain their original authority. A demo administrator issues no global admin grants.
- `OrderService` owns lifecycle and idempotency. Legacy orders keep their JPA persistence. `DemoOrders` uses qualified JDBC on the same connection pool. Demo order admission and the quota check serialize on the scope row. `SignedPaymentIngress` verifies the raw bytes and validates the event for both realms before calling the shared transactional `PaymentService`. The scoped payment action locks its order, reads the persisted amount and generates a stable event identity from scope and order.
- `DispatchRepository` uses fixed SQL templates with bound scope values. The worker reads demo job scope from PostgreSQL and carries it into every queue publication and virtual-thread task. Reservation and acceptance keep the order-before-rider lock sequence, pending reservations and a fresh capacity check. Demo job and payment rows reference same-scope orders. Offers reference both a same-scope order and a same-scope rider.
- Legacy Redis keys remain usable by the original binary. The demo Redis namespace is `tomato:demo:{scope-id}:` with distinct dispatch, GEO, heartbeat and last-known keys. The location script applies a key TTL to demo GEO/heartbeat writes and enforces freshness on reads. Worker batches are bounded independently by realm. A lost Redis dispatch signal can be republished from its committed SQL job.

## Backend workflow and configuration

| Operation | Route |
| --- | --- |
| Start a restricted session | `POST /api/demo/sessions` with `X-Demo-Invitation` |
| Provision actors with the session grant | `POST /api/demo/actors` |
| Place or replay an order with a scoped customer token | `POST /api/demo/orders` with `Idempotency-Key` |
| Read an owned order and change its status | `GET /api/demo/orders/{id}` and `POST /api/demo/orders/{id}/status` |
| Simulate successful payment with the session grant | `POST /api/demo/orders/{id}/payments/simulate` |
| Send a location, list offers and accept one | `POST /api/demo/riders/{id}/location`, `GET /api/demo/riders/{id}/offers`, `POST /api/demo/riders/{id}/offers/{offerId}/accept` |

Both `TOMATO_DEMO_ENABLED` and `TOMATO_DEMO_ADMISSION_ENABLED` default to false. The latter allows invitation-based admission only when the former is enabled. The demo route group uses `TOMATO_DEMO_JWT_SECRET_BASE64` and `TOMATO_DEMO_PAYMENT_SECRET`. Admission adds `TOMATO_DEMO_ADMISSION_CODE`. Supply them privately. The tests inject disposable values.

The default session lifetime is 3,600 seconds, with up to 12 current sessions and 128 retained sessions per database. Set `TOMATO_DEMO_SESSION_SECONDS`, `TOMATO_DEMO_MAX_ACTIVE_SESSIONS` and `TOMATO_DEMO_MAX_RETAINED_SESSIONS` to adjust these within validated bounds. An administrator can provision once, with 1–8 actors per role and rider capacity 1–4. Each scope has 32 distinct order submissions. An equivalent replay does not use another slot.

## Qualification and reproduction

The qualification uses Testcontainers with disposable PostgreSQL 17 and Redis 7.4 on loopback. The exact-baseline test starts packaged JARs in separate processes on ephemeral ports against the same disposable stores. It stops one binary before starting the next.

Run from Windows PowerShell at the repository root with `JAVA_HOME` set to a Java 21 JDK. Docker Desktop must be running Linux containers. Use a fresh path under `target` for the archive. Do not run Maven `clean` between preparing the archive and running this test.

~~~powershell
$dir = 'target/phase10.2/baseline-898cd62'
$zip = 'target/phase10.2/baseline-898cd62.zip'
New-Item -ItemType Directory -Path 'target/phase10.2' -Force | Out-Null
git archive --format=zip -o $zip 898cd626ad23f716ea30d4a0eae4f7956a68c19d
if ($LASTEXITCODE -ne 0) { throw 'Baseline archive failed.' }
Expand-Archive -LiteralPath $zip -DestinationPath $dir
Push-Location $dir
try {
    .\mvnw.cmd -B -ntp -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw 'Baseline build failed.' }
} finally { Pop-Location }
$baseline = (Resolve-Path "$dir/target/tomato-live-0.1.0-SNAPSHOT.jar").Path
$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine'
.\mvnw.cmd -B -ntp "-Dphase102.baseline.jar=$baseline" verify
~~~

Add `'-Dit.test=DemoIsolationIT,DemoRollbackIT'` for the focused integration run. The rollback test requires the explicit JAR path and is skipped in an ordinary suite without it.

**Final qualification passed on Temurin Java 21.0.12.1.** The complete suite ran **141 tests** in **5 minutes 43 seconds**, with zero failures, errors or skips. Surefire ran 18 unit tests. Failsafe ran 123 integration tests, including the rollback rehearsal and the default-off migration and admission check. The local Maven output is at `target/phase10.2/java21-verify.log`.

The focused run passed 18 unit tests and five demo integration tests. `DemoIsolationIT` exercised both migration histories, overlapping rider coordinates, mixed-realm credentials, the same-scope foreign keys, two-connection pool reuse, session quotas, expiry, concurrent payment and acceptance, and injected failures at the payment insert, READY job insert and reservation reschedule. It also paused the test Redis container, confirmed the committed job survived, and verified offer expiry, re-offering and acceptance after recovery.

The first full run on Java 26.0.2 passed 140 of 141 tests. The existing `TrackingIT.distinguishesStalePresenceFromRedisOutageAndRecoversAfterBoth` reported a client `HttpTimeoutException`. The test holds Redis paused for 15 seconds while its SSE request has a 10-second request timeout. Java 26 applies that timeout through response-body consumption. The tracking test and its assertions were kept intact. [Java 26 HttpRequest.Builder documentation](https://docs.oracle.com/en/java/javase/26/docs/api/java.net.http/java/net/http/HttpRequest.Builder.html#timeout(java.time.Duration))

The Temurin 21 rollback rehearsal used an archive-built `898cd62` JAR with SHA-256 `1fa920576c1cb822e0e9d8fd22ff4c028a822eb13ff933c2d401b5764cf6bd77`. On the same disposable stores, it performed legacy readiness, provisioning, order placement, unpaid rejection, signed payment, dispatch and assignment. It checked that legacy requests could neither read nor pay the demo order and that legacy dispatch created no demo offer. The pending demo order, payment, job and migration history remained intact. After restarting the candidate, the original demo session accepted a scoped offer for that order and the job cleared.

## Changed-file inventory

| Directory | Files |
| --- | --- |
| `src/main/java/com/tomato/live/auth` | `AuthenticatedActor.java`, `SecurityConfiguration.java` |
| `src/main/java/com/tomato/live/demo` | `DemoJwtTokens.java`, `DemoMigration.java`, `DemoScopes.java`, `DemoSessionController.java`, `DemoSessions.java`, `ExecutionScope.java` |
| `src/main/java/com/tomato/live/dispatch` | `DispatchRepository.java`, `DispatchTransactions.java`, `DispatchWorker.java`, `RiderOffersController.java` |
| `src/main/java/com/tomato/live/order` | `CustomerOrder.java`, `DemoOrders.java`, `OrderController.java`, `OrderService.java` |
| `src/main/java/com/tomato/live/payment` | `DemoPaymentController.java`, `PaymentService.java`, `PaymentWebhookController.java`, `SignedPaymentIngress.java`, `VerifiedPaymentRepository.java`, `WebhookSignatureVerifier.java` |
| `src/main/java/com/tomato/live/rider` | `RiderLocationController.java`, `RiderLocations.java` |
| `src/main/resources` | `application.yml`, `db/demo-migration/V1__sessions_and_scopes.sql`, `db/demo-migration/V2__scoped_domain.sql`, `redis/rider-location-write.lua` |
| `src/test/java/com/tomato/live` | `InfrastructureIT.java`, `demo/DemoHttp.java`, `demo/DemoIsolationIT.java`, `demo/DemoRollbackIT.java` |
| `docs` | `phase-10.2a-report.md` |

## Remaining scope

Phase A retains demo rows after expiry. Admission stops at the retained-session cap. The scoped Redis data uses expiry and the scheduler ignores expired scopes. Actor provisioning is one-shot. Recovery of a lost session or actor credential response remains outside this phase. Durable run admission, fencing, audited deletion and partial reports belong to the Simulator phase. Browser payment, scoped tracking and support routes, and runtime inference preferences also remain outside this phase. Keep public admission disabled pending deployment qualification.

**Recommendation — PASS for Phase 10.2B development.** Qualification used disposable local stores. The `phase-10.2` branch remains at `898cd62` with the implementation and report unstaged.

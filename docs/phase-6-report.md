# Tomato Live Phase 6 report

## Baseline and architecture

The clean working tree started on `main` at `a8fb26c`, tracking `origin/main`. The supplied Phase 5 baseline was 66 automated tests and 11 manual checks. The source and earlier reports established the existing JWT role model, payment gate, order pessimistic lock and Redis rider location interface. The original evaluator specifies the offers payload and bodyless accept route. This implementation returns HTTP 200 with the assignment IDs on acceptance.

The restaurant's READY transition inserts a unique row in `tomato.dispatch_jobs` in the same PostgreSQL transaction as the state change. The HTTP operation returns without searching for riders or waiting on Redis. A worker queries a bounded batch of due jobs, publishes their UUIDs and due-time priorities to Redis sorted set `tomato:dispatch:ready`, and atomically pops a bounded batch using `ZPOPMIN`. Redis is a signalling queue. PostgreSQL retains the schedule until assignment, so a lost publication, pop, restart, or duplicate delivery can be recovered by a later poll. A work snapshot includes its due timestamp and round. Reservation and rescheduling recheck that snapshot under the order lock, so an older worker cannot overwrite a newer attempt. [Redis ZPOPMIN](https://redis.io/docs/latest/commands/zpopmin/)

Redis discovery and queue operations run outside database transactions. Within a work batch, Java virtual threads handle independent jobs. PostgreSQL serializes competing writers across workers and application instances.

## Schema and lifecycle

V5 keeps V1–V4 intact and adds two tables. It registers pre-existing READY orders during migration.

| Table | Authoritative state and constraints |
| --- | --- |
| `tomato.dispatch_jobs` | One row per READY order awaiting assignment. The due-time index supports bounded reconciliation. The due time advances to the offer deadline or the retry time. |
| `tomato.dispatch_offers` | One row per offer. Tracks rider, order, retry round, creation, deadline, acceptance and resolution timestamps. A unique order/round/rider key prevents repeated offers to the same rider in one round. A partial unique order index permits one PENDING, ACCEPTED, or COMPLETED record per order. The rider/status/deadline index supports offer listing and occupied capacity counts. |
| `tomato.actors` | The existing rider row holds configured capacity and is the serialization lock for capacity decisions. Restaurant coordinates are the pickup source. |

An offer starts **PENDING**. Deadline expiry makes it immediately unusable and immediately excludes it from occupied capacity. A worker later changes it to **EXPIRED** and tries another rider. Acceptance changes it to **ACCEPTED**, which is the authoritative active assignment. Delivery changes it to **COMPLETED**, keeping the assignment history while releasing the slot. A repeat of a completed delivery or a successful acceptance leaves committed state intact. [PostgreSQL partial indexes](https://www.postgresql.org/docs/17/indexes-partial.html)

PostgreSQL's clock supplies creation, deadlines and acceptance timestamps. Acceptance checks the deadline again after obtaining the rider lock. Capacity counts include ACCEPTED assignments and PENDING offers whose deadline is still in the future. All writers that can claim, consume or complete a rider slot lock the order first, then at most one rider row. The worker expires old rows under the order lock, since they already ceased occupying capacity at their deadline. Capacity is derived from durations and states in SQL. A failed transaction rolls back both the offer and its schedule, leaving no independent counter to repair. [PostgreSQL row locks](https://www.postgresql.org/docs/17/explicit-locking.html) · [PostgreSQL clocks](https://www.postgresql.org/docs/17/functions-datetime.html#FUNCTIONS-DATETIME-CURRENT)

## Candidate selection, expiry and recovery

The worker searches around the restaurant pickup point using the Phase 5 nearest-first online query. It filters riders already attempted in this round, uses a SQL capacity prefilter, then rechecks live location before entering the transaction and rechecks capacity and heartbeat deadline after locking. The search ordering is based on the Redis discovery snapshot. The latest position is checked against the configured radius before reservation. Redis and PostgreSQL clocks should remain synchronized when deployed on separate hosts.

When an offer expires, an untried eligible rider in the same round is considered next. With no eligible untried rider, the job waits for the retry interval and starts another round if riders were already tried. A returning rider can receive work on a later attempt. A late acceptance always checks the database deadline, including when Redis is down or a sweep is delayed. The offer policy honors an already-issued offer until its deadline even if the rider becomes offline. An accepted assignment persists across heartbeat loss.

Redis errors leave SQL work recoverable and the worker backs off. Acknowledgement never depends on delivery of the Redis signal. The worker records internal Micrometer counters under `tomato.dispatch.*` for attempts, created/accepted/expired offers, awaiting riders, retries and failures. Errors log the order ID and exception class. Existing health endpoints retain their established visibility and semantics.

## Public APIs and authorization

All rider actions require a valid rider JWT. Rider route IDs must match the signed subject and a rider record. Offer acceptance also checks the stored offer owner.

- **GET** `/api/riders/{id}/offers` returns HTTP 200 and `{"offers":[{"offer_id":"<uuid>","order_id":"<uuid>"}]}`. An empty result is `{"offers":[]}`. Only currently actionable PENDING offers appear.
- **POST** `/api/riders/{id}/offers/{offerId}/accept` takes no body and returns HTTP 200 and `{"offer_id":"<uuid>","order_id":"<uuid>","rider_id":"<uuid>"}`. Repeat acceptance for the same rider returns the same assignment.
- **GET** `/api/orders/{id}` preserves the prior fields and supplies `rider_id` when assigned. The assigned rider can read the order through delivery and afterward. Existing customer, restaurant and admin read rules still apply.
- **POST** `/api/orders/{id}/status` continues to use the existing body. Only the assigned rider may request PICKED_UP or DELIVERED. Acceptance leaves the order READY. Customer and restaurant rules, payment gating and cancellation restrictions remain as established.

The shared error format covers HTTP 400 for invalid IDs, 401 for invalid authentication, 403 for incorrect role or ownership, 404 `OFFER_NOT_FOUND` or `RIDER_NOT_FOUND`, and 409 for `OFFER_EXPIRED`, `OFFER_NOT_ACTIONABLE`, `RIDER_CAPACITY_EXHAUSTED` or an illegal lifecycle transition.

## Configuration

| Environment setting | Default | Supported values |
| --- | ---: | --- |
| `TOMATO_DISPATCH_RADIUS_METERS` | 3000 | 1–100,000 |
| `TOMATO_DISPATCH_OFFER_SECONDS` | 30 | 1–3600 |
| `TOMATO_DISPATCH_RETRY_MILLIS` | 1000 | 100–60,000 |
| `TOMATO_DISPATCH_POLL_MILLIS` | 250 | 50–10,000 |
| `TOMATO_DISPATCH_BATCH_SIZE` | 32 | 1–128 |

Polling drives publication, recovery and offer expiry. A higher polling or retry interval can delay reoffering. The separate deadline checks still apply at the exact configured deadline. Locations outside Redis GEO's latitude range cannot serve as pickup search centers. Those orders stay READY and retry.

## Files added and modified

| Path | Purpose |
| --- | --- |
| `src/main/resources/db/migration/V5__create_dispatch.sql` | Adds jobs and offers and backfills READY orders |
| `src/main/java/com/tomato/live/dispatch/DispatchRepository.java`, `DispatchTransactions.java` | SQL invariants, lock ordering, reservation and assignment decisions |
| `src/main/java/com/tomato/live/dispatch/DispatchWorker.java`, `DispatchSettings.java` | Background polling, Redis signalling, selection and configuration |
| `src/main/java/com/tomato/live/dispatch/RiderOffersController.java` | Rider list and accept routes with OpenAPI |
| `src/main/java/com/tomato/live/order/OrderService.java`, `OrderController.java`, `OrderResponse.java` | READY registration, assigned-rider access and capacity release |
| `src/main/resources/application.yml`, `compose.yaml`, `.env.example` | Settings and environment forwarding |
| `src/test/java/com/tomato/live/dispatch/DispatchIT.java` | Real PostgreSQL and Redis integration and bounded load test |
| `src/test/java/com/tomato/live/Phase2IT.java`, `order/OrderIT.java`, `payment/PaymentIT.java` | V5 migration assertions alongside earlier regression checks |
| `README.md`, `docs/phase-6-report.md`, `docs/phase-6-postman.md` | Product and verification docs |

## Verification and preliminary load

On 24 December 2026, the final Maven run reported `BUILD SUCCESS`. **82 tests passed**, comprising 10 Surefire unit tests and 72 Failsafe integration tests. There were zero failures, errors or skips. All 66 existing checks ran alongside 16 dispatch cases.

```powershell
$env:JAVA_HOME = 'C:\Users\Oggy\.jdks\temurin-21.0.12.1'
$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine'
.\mvnw.cmd -o -B -ntp verify
```

| Check | Observed result |
| --- | --- |
| Normal flow and authorization | A paid READY order produced an asynchronous offer at the restaurant pickup location. The assigned rider could read it, pick it up, and deliver it. Another rider and the restaurant were denied rider actions. Offers listed only the exact required fields. Tests rejected absent and invalid JWTs, cross-rider operations, missing offers and invalid status transitions. |
| Selection and expiry | A farther rider got work when the nearest was offline or full. An outside-radius rider was left out. Expiry hid the old offer, freed its slot and caused a reoffer. One case used the configured one-second deadline with the real PostgreSQL clock. Retry allowed a previously offline rider to get work. |
| Concurrent work and acceptance | PostgreSQL lock waits confirmed overlap before the tests released their gates. Duplicate workers produced one offer. Two accepts of that offer returned the same assignment. Capacity-one and the final capacity-two slot each admitted one winning reservation. SQL checked assignment and occupied counts after the races. |
| Concurrent expiry and delivery | A waiting acceptance evaluated the deadline after gaining the lock and rejected the expired offer. Delivery released the slot in the same transaction as completion. Concurrent dispatch could use the released slot, and repeating delivery left the next reservation intact. |
| Queue failure and restart | During a paused Redis test, READY committed and Redis publication failed. Work was still in PostgreSQL and was offered after Redis recovered. A restarted app found a job whose Redis signal had already been popped and preserved an existing pending offer. |
| Transaction rollback | Deferred PostgreSQL test triggers forced commit failures on READY registration and on offer creation. The first failure left the order ACCEPTED with no dispatch job. The second left the READY job available and zero occupied slots. A normal retry produced one offer. The corresponding exception logs were expected. |
| Migrations and packaging | The clean database applied V1–V5. The V4 upgrade preserved seeded actors, a verified payment and its READY order, and registered the READY job. Git diff confirmed V1–V4 are unchanged. Compose configuration validated, the final image built, and an isolated Compose run verified readiness, Swagger, a rider ping, signed payment, background offer creation, acceptance, pickup and delivery. |
| Manual instructions | Both guide snippets parsed under Windows PowerShell 5.1. Postman UI and the external evaluator remain for manual qualification. The repository index is empty. The private `.env`, development database and development Redis data were outside the test runs. |

The isolated Compose run used the temporary project `tomato-phase6-794bbb5d02`, an unused loopback HTTP port, `.env.example`, and ephemeral keys. The project and its test volume were removed after the smoke test. The final rebuild used the same isolated project name.

```powershell
docker --context desktop-linux compose --project-name tomato-phase6-794bbb5d02 --env-file .env.example config --quiet
docker --context desktop-linux compose --project-name tomato-phase6-794bbb5d02 --env-file .env.example up --build --detach --wait --wait-timeout 90
docker --context desktop-linux compose --project-name tomato-phase6-794bbb5d02 --env-file .env.example build app
git diff --check
```

### Preliminary load

The bounded local fixture ran on Windows with Temurin 21.0.12.1 and Docker Desktop Linux 29.10.2, using disposable PostgreSQL 17 and Redis 7.4. It created 100 riders with capacity two and 200 orders through signed payment, restaurant acceptance and READY. It sent an initial location wave and scheduled fresh pings five seconds apart. It ran the regular worker concurrently with HTTP offer acceptances. Latency measures each order's recorded READY update time to its first stored offer creation time. Dispatch retries count explicit deferrals.

| Metric | Observed |
| --- | ---: |
| Orders submitted / READY | 200 / 200 |
| Rider location pings | 200 |
| Offers created / accepted | 200 / 200 |
| Orders assigned | 200 |
| Duplicate assignments | 0 |
| Capacity violations | 0 |
| Dispatch latency median | 3808.74 ms |
| Dispatch latency p95 | 4612.03 ms |
| Errors / retries / outstanding orders | 0 / 0 / 0 |

The test sampled occupied capacity during acceptance and checked it in PostgreSQL afterward. The active assignments stayed in place for the run. The measurements describe local bursts and shared Docker resources. They do not include the external network or the complete Phase 9 workload.

To rerun the preliminary load case on its own:

```powershell
.\mvnw.cmd -o -B -ntp '-Dit.test=DispatchIT#boundedDispatchLoadWith100RidersAnd200PaidOrders' verify
```

[Dispatch integration results](../target/failsafe-reports/com.tomato.live.dispatch.DispatchIT.txt) · [Dispatch benchmark output](../target/failsafe-reports/TEST-com.tomato.live.dispatch.DispatchIT.xml)

## Limits and handoff

This is local qualification for one city's dispatch workflow. An issued offer uses polling, and an offline accepted rider requires a future operational resolution policy. The current phase keeps offer history for audit and has no archival job. Queue recovery uses SQL polling and at-least-once processing across replicas. Very dense pickup regions can produce large Redis candidate sets. Full evaluator-scale qualification, tracking and ETA remain future phases.

Suggested commit message is `Implement asynchronous rider dispatch and capacity-safe assignments`. [Manual Postman guide](phase-6-postman.md)

# Tomato Live — Phase 10.2C qualification

Stage C starts at `79ffba5` on `phase-10.2`, the committed terminal-free manual demo. The exact legacy rollback baseline is `898cd626ad23f716ea30d4a0eae4f7956a68c19d`. Qualification uses disposable PostgreSQL 17, Redis 7.4 and Temurin Java 21.

## Workload execution

| Profile | Riders | Restaurants | Customers | Orders | Submission window |
| --- | ---: | ---: | ---: | ---: | ---: |
| Smoke | 6 | 2 | 4 | 8 | 4 seconds |
| G2 | 100 | 20 | 40 | 200 | 60 seconds |
| Evaluation | 100 | 20 | 50 | 300 | 120 seconds |
| Stress | 100 | 20 | 50 | 300 | 30 seconds |

The Simulator exposes `GET/POST /api/demo/simulations`, `GET /api/demo/simulations/{id}`, and `POST /api/demo/simulations/{id}/cancel`. Only a valid restricted Admin can use these routes. Run reads and cancellation match the Admin's persisted session ID. Each start provides a client request UUID for retry while PostgreSQL stores a separate server-generated run UUID and the immutable profile and inference preference. Start retries with different settings are rejected. Cancellation is idempotent.

One server-owned virtual thread schedules the bounded workload independently of browser navigation. It provisions the fixed actors with rider capacity two, uses the shared order and signed simulated payment services, advances orders through the existing state machine, and waits for the real asynchronous dispatch worker. Riders report interpolated positions and have serial pickup and delivery routes even when capacity allows a second assignment. Phase 9 settings carried forward include the fixed seed `910`, 20 km/h travel, a five-second heartbeat and approximately 1.5-second offer polling, two to six seconds of restaurant preparation, pickup and delivery minimums of three and five seconds, and a one-second handoff. The first order, payment and offer paths exercise equivalent replay.

Order, payment, rider and support workload operations use the same application services in process. The four representative tracking observers use the actual SSE endpoint on the application's fixed loopback HTTP port. Their bearer grants can authenticate only to scoped tracking. They are scoped to the run and customer, and have the run deadline. Server-side timing and in-process execution keep the workload independent of the browser. Dispatch processes legacy and manual batches before a separate simulation batch of up to 16 due jobs per cycle.

## Run state, isolation and cleanup

- The additive V3 migration targets `tomato_demo`. It gives each run a distinct execution scope, retains one manual scope per session, and supplies the profile's run order limit separately from the manual quota of 32. Run reports stay in `tomato_demo.simulation_runs` after operational data is removed.
- PostgreSQL's partial unique index permits one uncleaned run across the database. `QUEUED` moves to `RUNNING` on worker claim. The worker renews a 30-second lease at progress checkpoints. The run deadline is capped at six minutes and at the owning session's expiry.
- Owner cancellation transitions to `CANCELLING`. Cancellation and completion compete on the same run row. SQL and Redis publication require the run to hold an active fence before each operation. Background dispatch SQL transactions hold the same fence. The Redis permit is checked atomically for simulation queue and location writes.
- Recovery fences expired or disabled work without replaying its commands. Expired session runs become `CANCELLED`, deadline exhaustion becomes `FAILED`, and abandoned worker leases become `INTERRUPTED`. `FINALIZING` indicates that operational writes are fenced and the independent audit is pending. The audit can change a requested completion to `FAILED` if the lifecycle, payment, allocation or required observation checks fail.
- The final audit runs in its own read-only repeatable-read transaction. It recomputes order and payment counts and totals, mismatched payment amounts, duplicate payment and assignment counts, outstanding jobs and reservations, and capacity from persisted offer history. The checkpoint includes a live read of delivery stages and historical occupancy. For an interrupted or cancelled run, the final database counts are authoritative and client-style measurements come from the last saved checkpoint.
- Commit the terminal report before cleanup. Cleanup takes the now-fenced report row lock and uses the run's persisted riders to derive the exact Redis keys. It atomically closes the run permit and deletes the queue, GEO, heartbeat and last-known keys. SQL removes scoped offers, jobs, verified payments, orders, actors and scope in foreign-key order. Only after verifying the Redis keys and deleting the ownership-guarded SQL scope does the transaction record `cleaned_at`. The short-lived closed Redis permit expires after seven minutes and blocks delayed operations. A failure leaves the report intact and retries after five seconds. Until verification, the run occupies the slot.
- The restricted Admin's own manual AI preference is stored on the session and defaults to permitting an already configured provider, preserving the prior manual behavior. Runs default to deterministic support and may opt in to at most three representative support requests. The configuration is frozen on admission. The global provider switch, configured endpoint, deadline, tool safeguards and model concurrency still govern every inference. The UI reports actual AI and fallback outputs.

## Qualification evidence

Frontend qualification passed 20 Vitest tests, TypeScript checking, ESLint and the production Vite build. Chrome passed **11 Playwright checks in 2.2 minutes**. The running OpenAPI description included all 20 checked paths. The browser drove the actual backend and captured live progress after assignment, the audited result, responsive mobile layout and the cancellation report. It also verified JSON export, a different session's empty run history, the credential-free production bundle and the legacy and scoped manual walkthroughs.

Browser qualification and screenshots are under `target/phase10.2c/`. The release output files are `browser-release.log`, `simulator-01-profiles.png`, `simulator-02-live.png`, `simulator-03-audited.png`, `simulator-04-mobile.png` and `simulator-05-cancelled.png`. The screenshot evidence is automated browser observation.

The release regression passed **147 backend tests** on Temurin 21.0.12.1 in **10m 11s**, with 18 unit and 129 integration tests and zero failures or errors. The regression run skipped the opt-in G2/Evaluation integration case. A separate Java 21 run passed that case in **7m 16s**, bringing release qualification to **148 distinct passing backend tests**. The Maven logs are `target/phase10.2c/java21-regression.log` and `target/phase10.2c/java21-load.log`. Earlier passes exposed a session-expiry classification race and a request containing no `aiRequested` field. The release run verifies the persisted-expiry fence and deterministic default. Chrome qualification also repeats after awaiting the manual settings response in the browser test.

Docker inspection confirmed that all 78 Testcontainers IDs from the qualification logs and all four disposable browser Compose projects had been removed.

### Final workload measurements

| Measurement | Smoke | G2 | Evaluation |
| --- | ---: | ---: | ---: |
| Submitted, paid, ready, assigned, picked up and delivered | 8 | 200 | 300 |
| Verified payment total | ₹340.00 | ₹8,500.00 | ₹12,750.00 |
| Submission window, seconds | 4.006 | 59.963 | 119.998 |
| Drain after final placement acknowledgement, seconds | 89.677 | 106.687 | 113.730 |
| Elapsed workload, seconds | 93.759 | 166.786 | 233.796 |
| Recorded operations | 581 | 16,345 | 23,057 |
| READY to observed offer discovery p95, ms | 1694 | 1602 | 1668 |
| READY to confirmed assignment p95, ms | 1705 | 1614 | 1679 |
| Placement to delivery p95, ms | 90841 | 96073 | 102971 |
| Assignment to simulated delivery p95, ms | 86023 | 90411 | 98060 |
| Loopback tracking HTTP connection p95, ms | 34 | 43 | 15 |
| Redis position to SSE event p95, ms | 969 | 1008 | 935 |
| SSE opens / terminal closures | 4 / 4 | 4 / 4 | 4 / 4 |
| AI / deterministic fallback responses | 0 / 3 | 0 / 3 | 0 / 3 |
| Peak historical rider occupancy | 2 | 2 | 2 |

Every profile passed with zero unexpected operation failures, duplicate payments, duplicate assignments, historical capacity violations, outstanding dispatch jobs and active reservations. Each verified cleanup on its first attempt. The local reports are `release-smoke.json`, `release-g2.json` and `release-evaluation.json`. Stress remains an exploratory profile. The measured release workloads are Smoke, G2 and Evaluation.

Operations are actual in-process lifecycle calls plus the separately counted tracking HTTP opens. Offer discovery measures from the confirmed READY operation to rider polling, and assignment measures to confirmed acceptance. Delivery times include the simulated physical legs and rider queueing. SSE propagation is from the Redis timestamp of a distinct updated position to receipt on loopback. These figures are from the final local runs.

### Cancellation, fencing and cleanup evidence

- Concurrent admissions produced one `202` and one `409`. Replaying the accepted request returned the same run. Foreign Admins received `404` for inspect and cancel, scoped actors `403` for the run list, and legacy bearer grants `401`.
- The cancelled Smoke fixture retained eight submitted and paid orders, one READY order, one outstanding job and one active reservation at audit. It recorded zero deliveries. The saved checkpoint preceded the final audit and records only the operations observed by then. No delivery results were synthesized.
- Redis pause forced the first cleanup attempt to fail after the report was persisted. A test-only foreign key then interrupted SQL deletion after the Redis keys were removed. The SQL graph remained intact. The third attempt verified both stores and cleared the slot. A repeated cleanup skipped the verified run. A stale lease and a late location write were rejected after cancellation. Both manual sessions and the legacy order and rider keys were still usable. The partial report is `release-cancelled.json`.
- Session expiry fenced further commands, kept the partial report and returned `401` for the expired Admin grant. The completion-boundary regression exercised concurrent cancellation and kept a single audited terminal decision.

### Inference qualification

With the global provider disabled, an AI-opted Smoke run returned three deterministic fallbacks. With the local mock enabled, one manual session opted out without sending a provider request while a second session received an AI response. An omitted `aiRequested` value opened a deterministic run even though the session permitted manual AI. An explicit opt-in produced three validated AI answers in six mock exchanges while the manual preference changed independently. The workload measurements above use real backend services and deterministic support. The AI opt-in test uses the mock transport.

### Exact-baseline rollback

The exact rollback test passed in **48.93 seconds** on the release candidate. The same disposable stores held a pending manual order, a persisted cancelled simulation report, and a second run with outstanding job and payment records when the candidate process was terminated. The exact `898cd62` binary exercised legacy provisioning, signed payment, dispatch and assignment. The restored candidate resumed the manual order, audited the expired worker lease as `INTERRUPTED` and verified cleanup. The retained simulation report matched before, during and after rollback. Flyway histories remained intact throughout the rehearsal.

The verified baseline JAR is built from a Git archive. The recorded SHA-256 is `1fa920576c1cb822e0e9d8fd22ff4c028a822eb13ff933c2d401b5764cf6bd77`.

## Reproduce

Use a Java 21 JDK, Docker Desktop Linux containers and Windows PowerShell at the repository root. Build the exact baseline archive and jar as described in the [Phase 10.2A reproduction steps](phase-10.2a-report.md#qualification-and-reproduction), then set `$baseline` to that jar's absolute path.

~~~powershell
$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine'
.\mvnw.cmd -B -ntp "-Dphase102.baseline.jar=$baseline" "-Dphase102.qualify.load=true" verify
Push-Location frontend
npm.cmd ci
npm.cmd test
npm.cmd run typecheck
npm.cmd run lint
npm.cmd run build
Pop-Location
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\frontend\scripts\demo-stack.ps1 -Qualify
~~~

Omit `-Dphase102.qualify.load=true` for the normal suite without the G2 and Evaluation workload qualification. Retain the baseline artifact across the Maven invocation. Add `-Simulator` to the isolated interactive launcher to try the workspace locally. The independent backend flag is `TOMATO_DEMO_SIMULATOR_ENABLED=false` by default. Enable it only with the scoped backend after target checks. The local browser walkthrough and private invitation handling are in the [demo guide](phase-10-guide.md#run-the-simulator).

To run just the two larger profiles after the regression suite, use:

~~~powershell
.\mvnw.cmd -B -ntp '-Dit.test=SimulationIT#g2AndEvaluationQualifyOnDisposableStores' '-Dphase102.qualify.load=true' verify
~~~

## Operational limits

- One uncleaned run per database and 20 retained reports per session. Reports remain stored after session expiry, while API access still requires the original valid Admin grant. A full tab refresh clears its memory-only grant without cancelling the workload.
- Stats describe the fixed synthetic topology. SSE propagation runs from committed Redis position time to observation by the loopback client. HTTP connection duration, domain operations, dispatch latency and simulated travel are measured separately. Tracking uses the application's loopback HTTP port.
- The measured environment is local Java 21 and Docker Desktop, with a local mock for AI opt-in. Target t3.small capacity, live inference and deployed proxy behavior need their own smoke check. The Simulator is independently disabled by default. Quiesce Stage C simulations and verify their cleanup before rolling back to a build with Stage A/B scoped dispatch. The exact `898cd62` rehearsal uses the separate legacy schema and keys.

## Changed files

| Directory | Files |
| --- | --- |
| Repository root | `.env.example`, `README.md`, `compose.yaml` |
| `docs` | `phase-10-guide.md`, `phase-10.2c-report.md` |
| `frontend` | `playwright.config.ts`, `scripts/demo-stack.ps1`, `tests/demo.pw.ts` |
| `frontend/src` | `api.ts`, `app.tsx`, `demo.tsx`, `simulator.tsx`, `style.css`, `types.ts` |
| `src/main/java/com/tomato/live/auth` | `SecurityConfiguration.java` |
| `src/main/java/com/tomato/live/demo` | `DemoInferenceController.java`, `DemoJwtTokens.java`, `DemoScopes.java`, `DemoSessions.java`, `ExecutionScope.java` |
| `src/main/java/com/tomato/live/dispatch` | `DispatchRepository.java`, `DispatchTransactions.java`, `DispatchWorker.java`, `RiderOffersController.java` |
| `src/main/java/com/tomato/live/order` | `CreateOrderRequest.java`, `DemoOrders.java`, `OrderResponse.java`, `OrderService.java` |
| `src/main/java/com/tomato/live/payment` | `DemoPaymentController.java`, `DemoPayments.java` |
| `src/main/java/com/tomato/live/rider` | `RiderLocations.java` |
| `src/main/java/com/tomato/live/simulation` | `SimulationAudit.java`, `SimulationController.java`, `SimulationCoordinator.java`, `SimulationMetrics.java`, `SimulationProfile.java`, `SimulationRuns.java`, `SimulationTracking.java`, `SimulationWorkload.java` |
| `src/main/java/com/tomato/live/support` and `tracking` | `SupportService.java`, `TrackingController.java` |
| `src/main/resources` | `application.yml`, `db/demo-migration/V3__simulation_runs.sql`, `redis/rider-location-write.lua` |
| `src/test/java/com/tomato/live` | `demo/DemoHttp.java`, `demo/DemoIsolationIT.java`, `demo/DemoRollbackIT.java`, `simulation/SimulationIT.java`, `support/SimulationAiIT.java` |

## Release decision and Git status

**PASS for deployment with the Simulator disabled by default.** Opening the Simulator to evaluators requires the target migration and HTTPS/SSE smoke checks and a Smoke run on that instance. Local workload qualification covers Smoke, G2 and Evaluation. Provider integration was qualified against a local mock.

The working branch is `phase-10.2` at `79ffba5`, with 34 modified tracked files, 15 new files and zero staged files. The reports, logs and screenshots under `target/phase10.2c/` are ignored qualification artifacts.

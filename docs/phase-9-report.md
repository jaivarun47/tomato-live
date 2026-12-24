# Phase 9 qualification report

## What was exercised

The simulator uses the public HTTP API for provisioning, customer idempotency, signed payments, restaurant preparation, rider pings, offer discovery and acceptance, pickup and delivery. SSE connections and support requests run alongside the order and rider tasks. It uses the committed backend revision `7301eac`. The Phase 9 Compose overlay enables authenticated metrics on the disposable loopback instance and disables external inference.

Python's standard library provides asynchronous workload scheduling and a bounded pool of synchronous HTTP connections. SSE readers have a separate bounded pool. The rider keeps a position interpolated along each leg and sends both periodic pings and a position at each pickup and delivery. Work can queue for an already occupied rider while the server has capacity available. The rider completes the physical legs before releasing capacity at delivery. [Execution guide](phase-9-guide.md)

## Correctness evidence

- On the first order of each profile, the simulator sends concurrent duplicate creates, payments and offer accepts. It checks identical order and assignment IDs and the accepted payment response. It also checks unpaid restaurant acceptance, pickup and delivery by an unassigned rider, terminal reversal and access to another customer's tracking stream.
- The live PostgreSQL sample reads each rider's active occupancy from a single committed database view. The sample includes pending unexpired reservations and accepted assignments. The final query checks all orders, offers and payments for the fixture and reconstructs the highest occupancy from persisted offer history. It treats an accepted offer as one continuous reservation from creation through delivery. An expired pending reservation ends at its deadline even if a worker marks it expired later. Simultaneous start and end edges are combined to model half-open intervals. Zero observed violations and zero reconstructed violations provide stronger evidence than a final empty queue.
- The simulator compares the API assignment identities with its own observed assignment history, verifies delivered order counts and checks that completed assignments leave no active occupancy. The SQL read filters on the fixture actor IDs. The backend's unique current-order constraint and serialized reservation writes remain independent safeguards.
- Each tracked order starts unassigned. Observers check assignment identity, live position, ETA, pickup and terminal snapshots. The extra subscriber disconnects and reconnects after the offer is accepted, while the original subscriber continues. A terminal event must be followed by EOF. The backend regression suite also checks registry cleanup, offline and unknown presence, stale location retention, and suppression of live location on terminal orders.
- The support sample asks about the assigned order after pickup. It checks lifecycle, assignment, fresh presence and evidence, and compares ETA to SSE whenever both channels expose the same rider-location timestamp for the same status.

## Concurrency and recovery profile D

These full-suite cases use dedicated Testcontainers. Their synchronized races complement the workload samples.

| Evidence | Existing test |
| --- | --- |
| Equivalent concurrent order creation and identical payment deduplication | `OrderIT.createsOneOrderWhenEquivalentHttpRequestsOverlap` and `PaymentIT.serializesConcurrentDuplicateEvents` |
| Concurrent assignment of a single order and competition for the final capacity slot | `DispatchIT.concurrentWorkersAndAcceptsForOneOrderProduceOneAssignment` and `DispatchIT.concurrentOrdersCompeteForTheFinalCapacityTwoSlot` |
| An acceptance blocked on an order lock cannot beat the real deadline | `DispatchIT.acceptanceWaitingOnTheOrderCannotBeatTheActualDeadline` |
| Delivery races with a new reservation and releases capacity once | `DispatchIT.deliveryRacingWithDispatchReleasesTheSlotOnlyOnce` |
| Redis interruption preserves the PostgreSQL job and restart recovers outstanding dispatch work | `DispatchIT.redisPublicationFailureLeavesCommittedWorkRecoverable` and `DispatchIT.restartRecoversAPoppedSignalAndKeepsAlreadyIssuedOffers` |
| Offline riders remain excluded, active assignment retains stale location, fresh ping restores position | `TrackingIT.retainsPointThroughLiveCleanupAndExcludesOfflineRiderFromDispatchUntilAnotherPing` |

The historical occupancy reconstruction assumes the persisted timestamps and offer history were retained for the whole run. Polling observes committed states and can miss activity between samples. The race tests explicitly exercise those contested transitions. This evidence does not instrument every transaction interleaving.

## Workload results and limitations

Reports include the configured seed and environment, start and finish timestamps, success and rejection counts, latency distributions, expiry and retry metrics, outstanding work, SSE counts, and failed checks. The qualification data are synthetic and local. A compact pickup area and delivery radius exercise the evaluator's API paths with reasonable rider trip times. They do not model real traffic, wide radius searches, production network latency or production resource limits.

On 25 December 2026, `.\mvnw.cmd -o -B -ntp verify` passed **135 backend tests** (18 unit and 117 integration, zero failures, errors or skips) in 4 minutes 27 seconds. This includes Profile D. The first attempt ran the 18 unit tests and failed to initialize the integration suites because the Docker Linux engine was stopped. The complete rerun passed after starting the engine.

Profile A passed before the larger workloads. All eight orders were created, paid, assigned and delivered. The last create acknowledgement was at 4.046 s, followed by 97.596 s of drain. All five SSE streams received terminal events and closed. The live audit took 51 occupancy samples and observed peak occupancy of two. The history reconstruction also found a peak of two with zero violations, duplicate assignments or remaining work. The smoke run overlapped the backend verification run.

Qualification ran locally on Windows 11, Python 3.14.6, Java 21, Docker Desktop Linux 29.10.2, PostgreSQL 17 and Redis 7.4 using seed `910`. The PowerShell runner explicitly keeps native Python flags as an array. An initial Windows PowerShell attempt split scalar `-B` into characters and launched Python interactively. The corrected runner passed smoke and confines cleanup to its generated project.

### Profile outcomes

| Measurement | A · Smoke | B · G2 | C · Evaluation |
| --- | ---: | ---: | ---: |
| Created, paid, assigned and delivered | 8 each | 200 each | 300 each |
| Riders | 6 | 100 | 100 |
| Actual submission start window | 4.002 s | 60.015 s | 120.002 s |
| Final create acknowledgement | 4.046 s | 60.041 s | 120.018 s |
| Final delivery from workload start | 101.642 s | 161.900 s | 219.721 s |
| Drain after final create acknowledgement | 97.596 s | 101.859 s | 99.704 s |
| Delivered by 120 seconds | 8 | 160 | 137 |
| Successful / all HTTP responses | 611 / 621 | 15,890 / 15,900 | 21,775 / 21,785 |
| Unexpected HTTP outcomes | 0 | 0 | 0 |
| Accepted / created offers | 8 / 8 | 200 / 200 | 300 / 300 |
| Retry / expiry counter increments | 0 / 0 | 0 / 0 | 0 / 0 |
| Outstanding orders / offers / jobs | 0 / 0 / 0 | 0 / 0 / 0 | 0 / 0 / 0 |
| Duplicate assignments / historical capacity violations | 0 / 0 | 0 / 0 | 0 / 0 |
| Live SQL occupancy samples / observed peak / violations | 51 / 2 / 0 | 81 / 2 / 0 | 110 / 2 / 0 |
| Median periodic ping interval | 5.008 s | 5.006 s | 5.006 s |
| Successful rider pings including waypoints | 143 | 3,733 | 5,087 |

Each profile passed all assertions. Each recorded ten expected non-2xx responses from permission checks, invalid transitions and reads of counters that had yet to be registered. The first progress observation with every order assigned was at 20.1 s in A, 70.2 s in B and 130.4 s in C. These are observation bounds from the progress interval. Exact per-order assignment latency comes from PostgreSQL.

### Dispatch and HTTP latency

All values are milliseconds. C uses nearest-rank percentiles. The full reports contain distributions for every measured operation and all profiles.

| Metric | A p95 | B p95 | C median | C p95 | C p99 | C max |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Order creation HTTP | 134.48 | 99.58 | 16.60 | 29.66 | 39.82 | 167.81 |
| Payment verification HTTP | 42.03 | 25.22 | 11.75 | 22.21 | 30.09 | 48.59 |
| Periodic location ingestion HTTP | 25.65 | 18.71 | 8.03 | 18.08 | 27.13 | 59.02 |
| Server READY to first offer | 519.58 | 344.98 | 156.52 | 281.05 | 322.18 | 338.46 |
| Server READY to accepted assignment | 1,753.66 | 1,607.61 | 876.68 | 1,646.51 | 1,705.15 | 1,788.30 |
| Client READY request to observed offer | 1,746.79 | 1,606.39 | 878.64 | 1,643.96 | 1,707.15 | 1,782.83 |
| Client discovery to acceptance | 158.96 | 54.71 | 15.37 | 25.78 | 38.76 | 54.19 |
| Creation acknowledgement to delivery | 100,976.59 | 98,278.15 | 67,276.23 | 99,194.80 | 106,792.40 | 114,072.40 |

In C, every first offer was recorded within 339 ms of READY and every acceptance within 1.79 s. The 1.5-second rider poll is visible in the gap between offer creation and acceptance. After assignment the median delivery time was 61.94 s. Physical movement, restaurant pickup handoffs and serial service of queued assignments accounted for the long completion and drain times. This is evidence for the measured topology and load.

### SSE, support and resources

| Measurement | A | B | C |
| --- | ---: | ---: | ---: |
| Subscriptions with initial, assigned and terminal snapshots | 5 | 19 | 25 |
| Peak connected subscriber workers | 5 | 16 | 13 |
| Terminal EOFs / remaining clients / stream errors | 5 / 0 / 0 | 19 / 0 / 0 | 25 / 0 / 0 |
| Primary subscribers that observed pickup | 4 | 18 | 24 |
| Reconnects with current assignment | 1 | 1 | 1 |
| Position changes / ETA changes | 37 / 37 | 226 / 212 | 333 / 316 |
| Eligible position pings without a distinct match | 2 of 37 | 14 of 228 | 6 of 332 |
| Matched ping-to-SSE propagation p95 | 927.59 ms | 965.53 ms | 968.41 ms |
| Consistent support responses / same-point ETA comparisons | 2 / 3 | 6 / 5 | 8 / 9 |

Every paired ETA comparison agreed. The test rejected one cross-customer subscription per profile and observed no assignment or tracking-state mismatches. The Phase 7.1 integration tests separately verify cleanup of the server-side subscription registry.

At the C mid-submission Docker sample, the app used 84.82% CPU and 526.2 MiB, PostgreSQL 16.59% and 69.77 MiB, and Redis 7.77% and 6.277 MiB. The B app sample was 151.00% CPU and 499.4 MiB. These are single Docker readings. No backend defect required a source change. The app, PostgreSQL and Redis were removed only from the three generated workload projects after their reports were written.

JSON and human-readable artifacts are under `target/phase9/` with prefixes `smoke`, `g2` and `evaluation`. They include actual timestamps, operation and error counts, the seed, latency distributions, resource samples and test verdicts.

The SSE propagation sample matches observed positions to actual posted coordinates. The application polls and coalesces updates. Unmatched eligible pings therefore identify observations that did not have a distinct matched snapshot and cannot prove transport loss. Docker CPU and memory samples are snapshots rather than utilization peaks. The rider position, travel and ETA estimates are geographic approximations.

## Files

| File | Purpose |
| --- | --- |
| `tools/load/simulator.py` | Profile scheduling, API actors, movement, verification and reports |
| `tools/load/observations.py` | Bounded HTTP and SSE clients and latency distributions |
| `tools/load/audit.py` | Scoped PostgreSQL and Docker resource evidence |
| `tools/load/compose.phase9.yaml` | Isolated metrics and AI-off override |
| `tools/load/run-phase9.ps1` | Windows runner and project cleanup |
| `README.md`, `docs/phase-9-guide.md`, `docs/phase-9-report.md` | Entry point, reproduction and compact evidence |

Live Gemini qualification belongs to Phase 8.1. Phase 9 uses deterministic support fallback and leaves the manual environments outside the workload and recovery commands.

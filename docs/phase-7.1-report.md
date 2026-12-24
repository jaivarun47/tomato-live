# Phase 7.1 tracking resilience report

## Source inspection

Phase 7 used the same live Redis positions for tracking and dispatch. The shared live read already distinguished a Redis exception from a successful read with no fresh member. A successful read after the heartbeat cutoff returned no location, and scheduled cleanup removed both live index entries. The accepted rider ID and status came from the same committed PostgreSQL projection. The investigation below reproduced the outage separately from heartbeat expiration before changing the production code.

## Retention and tracking architecture

Each successful ping saves one Redis string at `tomato:rider:{locations}:last:<rider UUID>`. The string contains the Redis server's acceptance time in epoch milliseconds and the same GEO coordinates used for the live point. `SET PX` replaces the full record and its expiration together. The ingestion Lua script assigns the server time within the serialized Redis operation and publishes the live heartbeat after storing the point. Concurrent requests are ordered by Redis acceptance because pings contain no device timestamp. Reads and maintenance leave the retention lease unchanged. [Redis Lua execution](https://redis.io/docs/latest/develop/programmability/eval-intro/) · [Redis SET expiration](https://redis.io/docs/latest/commands/set/)

`TOMATO_TRACKING_LAST_KNOWN_RETENTION_SECONDS` defaults to **86,400 seconds (24 hours)** from the last accepted ping. The setting allows values from the configured heartbeat timeout through **604,800 seconds (seven days)**. Live heartbeat and GEO cleanup can remove the live member while the retained record remains queryable until its own expiry. Storage scales with the number of riders that pinged within that window. Repeated pings for the same rider replace one bounded record, with no ping history or in-memory cache and no per-ping PostgreSQL write.

Tracking still groups subscribers by order and reads all distinct active riders in one Redis Lua call. The call uses a shared Redis clock value, checks the real live heartbeat and GEO member first, and consults the retained point for offline riders. A fresh pre-upgrade ping can still appear with the matching live timestamp until its heartbeat expires. The first ping on Phase 7.1 seeds the retained record. Dispatch uses its original live read and GEO search and never queries the retained keys. Phase 7.1 also preserves the transactional assignment and capacity paths in PostgreSQL.

## SSE contract

`GET /api/orders/{id}/track` keeps its customer-only authentication, `tracking` event name, complete initial snapshot, and existing bounded delivery. `rider_location_updated_at` is an ISO 8601 UTC timestamp for the location shown. A different timestamp can generate a new event even at the same position. The order ID, status, rider ID, coordinate object, tri-state presence and nullable integer ETA retain their types.

| Order or rider state | `rider_online` | Position and timestamp | `eta_seconds` |
| --- | --- | --- | --- |
| Active assignment and fresh heartbeat | `true` | Latest live point and its recording time | Existing geographical estimate |
| Active assignment and expired heartbeat | `false` | Last retained point and original time if available | `null` |
| Active assignment and Redis communication failure | `null` | Both `null` because Redis holds the point and there is no independent cache | `null` |
| Before assignment, including pending offers | `null` | Both `null` | `null` |
| Delivered | `null` | Both `null` | `0` |
| Cancelled | `null` | Both `null` | `null` |

Delivery preserves the historical rider UUID. Delivery and cancellation send the final snapshot and close the stream. Tracking does not continue publishing the rider's position for terminal orders. [README tracking contract](../README.md#track-an-order)

## Redis outage investigation

The isolated baseline check used the original Phase 7 production code, a real Redis container, and an open authenticated SSE connection on a `READY` order with an accepted assignment. The test backdated the heartbeat to distinguish expiry with Redis still serving requests, then sent a fresh ping and checked its SSE snapshot. Docker confirmed Redis was paused. The pause and recovery interval measured 15,131 ms. The state observed at the subscriber was as follows, in UTC on December 24, 2026.

| Observed UTC | Condition | Presence | Point | ETA |
| --- | --- | --- | --- | --- |
| 10:19:10.528 | Healthy Redis and expired heartbeat | `false` | Absent | `null` |
| 10:19:11.563 | Fresh ping before pause | `true` | Present | `281` |
| 10:19:13.586 | Redis confirmed paused | `null` | Absent | `null` |
| 10:19:26.757 | Redis responding after unpause | `true` | Present | `281` |

All four snapshots reported `READY` and an accepted rider. A new subscription opened during the pause also received unknown presence. The reported `false` during a fresh-heartbeat Redis communication failure did not reproduce in the baseline. A prior expiry or a snapshot from outside the communication-failure interval could explain the original observation. There is no timestamped record from that run to establish which occurred. Phase 7.1 changes the healthy-offline point retention while keeping the failure path distinct.

The Phase 7.1 regression run repeated the check with a 15,110 ms confirmed pause. Status and assignment were available throughout.

| Observed UTC | Condition | Presence | Location timestamp |
| --- | --- | --- | --- |
| 10:30:33.345 | Healthy Redis and expired heartbeat, point retained | `false` | 10:30:32.453Z |
| 10:30:34.369 | Fresh ping before pause | `true` | 10:30:33.367Z |
| 10:30:36.399 | Redis confirmed paused | `null` | `null` |
| 10:30:49.597 | Redis responding after unpause, no intervening ping | `true` | 10:30:33.367Z |

In a separate test the same open SSE connection observed an empty Redis restart at 10:30:21.144Z. Presence was `false` and the point and timestamp were absent. A new ping restored `true`, the point, and an ETA at 10:30:22.082Z. Both snapshots kept the accepted rider on the `READY` order.

## Restart and data loss

| Event | Result |
| --- | --- |
| Application restarts while Redis retains the key | A fresh authorized subscription reads the retained point and original time from Redis. |
| Redis pauses and resumes with its data intact | Tracking temporarily reports unknown live fields and restores the appropriate fresh or offline state once Redis responds. |
| Redis restarts with persisted data | Tracking uses the records Redis actually restores within their expiration and the heartbeat cutoff. |
| Redis restarts with no data or the last-known key expires | A healthy read with no fresh position reports `false` and unavailable coordinates and timestamp. A fresh ping recreates all location data. |

PostgreSQL retains active assignments and occupied capacity through all of these cases. Redis persistence configuration determines which location keys survive a Redis restart. The automated Redis restart fixture disables persistence to exercise the empty-data case. [Redis persistence](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/)

## Files and working tree

| Files | Change |
| --- | --- |
| `RiderLocations.java` and `redis/rider-location-write.lua` | Store and expire the last-known tuple in the ingestion path. |
| `redis/rider-tracking-read.lua` | Batch fresh presence and offline retained location lookups. |
| `TrackingSnapshot.java`, `TrackingSnapshots.java`, `TrackingController.java` | Timestamp, point/ETA rules, and OpenAPI changes. |
| `application.yml`, `compose.yaml`, `.env.example` | Pass through the retention setting. |
| `RiderLocationsTest.java`, `RiderLocationIT.java`, `TrackingSubscriptionTest.java`, `TrackingIT.java` | Configuration checks and focused tracking regression coverage. |
| `README.md`, Phase 7 report and guide, Phase 7.1 report and guide | Document the current contract and both phases' verification. |

Phase 7 and Phase 7.1 are available together as unstaged changes based on `573c7e8`. Existing migrations remain intact. The manual qualification project `tomato-phase7-manual` and its volumes were excluded from all test commands.

## Qualification and limits

`.\mvnw.cmd -o -B -ntp verify` passed **100 tests** (16 unit and 84 integration), with zero failures, errors or skips. The 12 tracking integration tests cover timestamps, stale retention and its expiry, concurrent pings, offline dispatch exclusion, Redis pause and restart, an app restart, terminal closure, independent subscribers, reconnects, and structured authorization and validation errors. The run also exercised the prior Phase 1–7 regression tests, including dispatch capacity and assignment races.

The Phase 7.1 tests use disposable PostgreSQL and Redis instances and real HTTP streams. The local smoke uses the same six riders, twelve orders, 24 active streams, 18 pings and 72 expected arrivals as Phase 7. It records the latency from the start of a ping wave to each subscriber's receipt of the update and measures cleanup after closing the streams. It also measures the retention key count and Redis-reported key bytes after the waves.

| Local smoke measurement | Phase 7 baseline | Phase 7.1 |
| --- | ---: | ---: |
| Successful rider pings during the measured waves | 18 | 18 |
| Peak simultaneous streams | 24 | 24 |
| Tracking updates received | 72 of 72 | 72 of 72 |
| Request or stream errors | 0 | 0 |
| Median update latency | 1,038 ms | 1,021 ms |
| 95th-percentile update latency | 1,054 ms | 1,058 ms |
| Maximum update latency | 1,058 ms | 1,059 ms |
| Remaining streams after disconnect | 0 | 0 |
| Cleanup time | 2,115 ms | 2,102 ms |

Six retained keys occupied **1,104 bytes** in Redis `MEMORY USAGE` after the three measured waves, or 184 bytes per rider in this fixture. Each key still had a positive TTL within the configured 24-hour limit. This measures the retained keys in the fixture and excludes the live indexes and total Redis process overhead. The measured latency remained near one refresh interval in both local runs.

The isolated packaged-app Compose check used a five-second heartbeat and an 18-second retention setting. Redis reported 15,463 ms of retention remaining after the first live frame. `curl.exe -N` observed the fresh point, the same point and timestamp while offline, disappearance after retention expired, restoration after a ping, and the final delivery snapshot followed by EOF. The disposable containers and volume were removed. A read-only check confirmed the existing manual project was still healthy on port 8077 and its PostgreSQL volume was present.

The retained position represents a historical point, so it has no ETA and does not make a rider dispatchable. During a complete Redis outage there is no durable or in-process point fallback. The local smoke is a bounded regression check and leaves production capacity and front-end behaviour unmeasured.

[Postman and curl requalification](phase-7.1-postman.md)

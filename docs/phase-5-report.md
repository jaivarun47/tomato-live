# Tomato Live Phase 5 report

## Baseline and scope

The working tree and index were clean on `main` at `fd5b926`, tracking `origin/main`. Phase 4's supplied qualification was 51 automated tests and 17 manual checks. Phase 5 added rider location ingestion, online presence, and a distance-ordered internal query. V1–V4 remain the applied Flyway history. PostgreSQL still holds actor roles, capacity and provisioned seed coordinates. Each valid ping checks the rider identity in PostgreSQL and writes the live location and heartbeat to Redis. Evaluation provisioning still returns the same IDs, tokens and capacity. Its seed coordinates leave riders offline until a successful ping.

## API

`POST /api/riders/{id}/location` uses a rider bearer JWT and `Content-Type: application/json`.

```json
{"lat":28.4744,"lng":77.5040}
```

A committed ping returns HTTP **204 No Content**. The UUID must match the signed subject and identify a rider in PostgreSQL. Both fields must be JSON numbers. Redis GEO's latitude range is inclusive from −85.05112878 to 85.05112878. Longitude ranges from −180 to 180. Invalid coordinates are rejected before writing. [Redis GEOADD](https://redis.io/docs/latest/commands/geoadd/)

| HTTP | Condition |
| --- | --- |
| 400 | Invalid UUID, missing or invalid coordinates, malformed JSON or incorrect field types |
| 401 | Missing or invalid bearer token |
| 403 | Caller has the wrong role or tries to update another rider |
| 404 | The authenticated subject has no matching rider record, `RIDER_NOT_FOUND` |
| 503 | Redis could not complete the operation, `RIDER_LOCATION_UNAVAILABLE` |

The earlier phases' JSON error schema and Actuator probes are reused. OpenAPI includes the request body, bearer scheme and response statuses.

## Redis data and freshness

| Key | Data type | Member and value |
| --- | --- | --- |
| `tomato:rider:{locations}:geo` | GEO sorted set | Rider UUID and Redis geospatial score |
| `tomato:rider:{locations}:heartbeat` | Sorted set | Rider UUID and the last successful ping time in Unix milliseconds |

The shared hash tag places both keys in the same Redis Cluster slot if the app later uses clustered Redis. Each UUID has one member per key. GEO positions are stored at Redis's geospatial precision. Nearby queries use `GEOSEARCH ... BYRADIUS ... ASC WITHDIST` and filter the candidates using their heartbeat in the same script. This scans geographic candidates in the radius and their backing search cells. [Redis GEOSEARCH](https://redis.io/docs/latest/commands/geosearch/)

Redis `TIME` supplies the clock for updates, reads and cleanup. The rider is online when both the indexed coordinate exists and the heartbeat is strictly newer than `now - timeout`. At exactly 60 seconds with default settings the rider is offline. `TOMATO_RIDER_HEARTBEAT_TIMEOUT_SECONDS` defaults to 60 and accepts 1 through 86,400. A different value must be consistent across application instances sharing Redis. [Redis TIME](https://redis.io/docs/latest/commands/time/)

## Atomic writes and bounded cleanup

Lua executes location refresh, heartbeat publication and cleanup on the Redis primary. Updates for one rider are ordered by script execution on the server. A later executing update replaces the coordinates, and pings that execute within one millisecond can share a timestamp. The script verifies both key types before writing, invalidates the member's old heartbeat to an expired score, writes the new GEO location, and publishes the fresh heartbeat last. If execution fails during writing, an expired marker can be cleaned and cannot publish a false online result. A lost key leaves the other key unable to establish online presence. Maintenance and ingestion discard a remaining whole key when its partner is missing. [Redis Lua scripting](https://redis.io/docs/latest/develop/programmability/eval-intro/) · [Spring Data Redis scripting](https://docs.spring.io/spring-data/redis/reference/redis/scripting.html)

Ingestion purges up to 16 expired members per ping. A scheduled sweep purges up to 256 every five seconds by default. Each sweep selects by score using the same clock and removes both records in one script. A refresh either runs first and stays above the cutoff, or runs afterward and recreates the member. Reads check the cutoff regardless of sweep lag. The optional Spring property `tomato.rider.cleanup-interval` controls the maintenance delay.

## Interface and failure behavior

- `RiderLocations.latest(UUID)` returns an optional fresh location with latitude, longitude and heartbeat timestamp.
- `RiderLocations.isOnline(UUID)` requires a fresh heartbeat and usable coordinates.
- `RiderLocations.nearby(lat, lng, radiusMeters)` returns online rider IDs, distances in meters, and heartbeat times in ascending distance order. The query has no HTTP endpoint. Assignment, offers, reservation and capacity availability belong to Phase 6.

Read and write failures surface as `503 RIDER_LOCATION_UNAVAILABLE`. Readiness continues to depend on Redis and PostgreSQL, and liveness follows application availability. A client can retry a failed ping. A connection timeout may obscure whether Redis already applied it, so clients should send their latest coordinates on retry. An application restart can use fresh locations from intact Redis. If Redis state is lost, riders need another ping to return online. The phase stores current location only, with no durable ping history. Large, dense query radii can still return many candidates and consume Redis script time.

## Files created and modified

| Path | Purpose |
| --- | --- |
| `src/main/java/com/tomato/live/rider/RiderLocationController.java`, `UpdateRiderLocationRequest.java` | Protected endpoint, ownership and identity checks, validation, and OpenAPI |
| `src/main/java/com/tomato/live/rider/RiderLocations.java`, `RiderLocationMaintenance.java` | Presence and nearby interface, cache failure handling, bounded maintenance |
| `src/main/resources/redis/rider-location-write.lua`, `rider-location-read.lua`, `rider-location-nearby.lua` | Atomic update and cleanup, fresh location lookup, and online radius query |
| `src/main/java/com/tomato/live/actor/ActorRepository.java` | Checks whether a signed rider UUID still has a rider record |
| `src/main/resources/application.yml`, `compose.yaml`, `.env.example` | Default heartbeat window and environment forwarding |
| `src/test/java/com/tomato/live/rider/RiderLocationIT.java`, `RiderLocationsTest.java` | Real PostgreSQL and Redis tests, validation tests and local benchmark |
| `README.md`, `docs/phase-5-postman.md`, `docs/phase-5-report.md` | Setup, manual verification and qualification evidence |

## Verification and performance

Verification on 24 December 2026 used Temurin 21.0.12.1 and the Windows Maven Wrapper with Docker Desktop's Linux engine 29.10.2. The complete Maven run finished with `BUILD SUCCESS`. **All 66 tests passed**, comprising 10 unit tests and 56 integration tests, with zero failures, errors or skips. The previous 51 checks ran alongside 2 new unit tests and 13 rider integration cases.

```powershell
$env:JAVA_HOME = 'C:\Users\Oggy\.jdks\temurin-21.0.12.1'
$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine'
.\mvnw.cmd -o -B -ntp verify
```

| Check | Observed result |
| --- | --- |
| API and validation | Test riders received empty 204 responses, with replacement at the same UUID. Missing and invalid JWTs, other roles, another rider's UUID, an invalid UUID, and a deleted rider were rejected. The suite tested missing coordinates, invalid types, non-finite values and both inclusive GEO edges. PostgreSQL seed coordinates were unchanged by updates. |
| Presence and search | Queries excluded candidates beyond the radius, riders without a heartbeat and riders at least 60 seconds old while the GEO member was still present. Results were ordered by distance. An isolated one-second heartbeat window exercised elapsed expiration without a long sleep. A new ping restored presence. |
| Cleanup and concurrency | A sweep over 257 stale entries removed 256 on the first pass and the last on the second. A fresh member survived. Overlapping updates to the same and different riders and a concurrent sweep retained one coherent record per rider. A Redis wrong-type error returned 503 and preserved the previous GEO member. |
| Redis outage and recovery | Pausing the isolated Redis container caused an update to return 503 and a presence read to fail with the same availability code. Readiness returned 503 while liveness returned 200. After resuming Redis, readiness returned 200 and a new ping succeeded. |
| Restart and data loss | A newly started application instance read live positions from the same Redis after the previous one closed. Deleting the location keys in isolated Redis made the tested rider offline until a new ping. |
| Runtime and regression | The Phase 1–4 suite passed. Compose validated and the application image built. A uniquely named Compose project started PostgreSQL, Redis and the app. Readiness returned UP, Swagger UI returned 200, a rider ping returned 204, and Redis contained one GEO member and one heartbeat. That test project and volume were removed. The development stack and private `.env` were outside qualification. |
| Documentation and schema | The integration test verified the bearer requirement and responses in generated OpenAPI. Both guide snippets parsed under Windows PowerShell 5.1. The previous V1–V4 migrations were unchanged. |

The Compose smoke test used `.env.example`, a temporary JWT key and a free loopback HTTP port. The key was supplied only to the smoke test shell. The main Docker commands were:

```powershell
docker --context desktop-linux compose --project-name tomato-phase5-e3d4dd1457 --env-file .env.example config --quiet
docker --context desktop-linux compose --project-name tomato-phase5-e3d4dd1457 --env-file .env.example up --build --detach --wait --wait-timeout 90
```

### Local rider ingestion benchmark

The integration benchmark provisioned 100 real test actors and issued 100 concurrent authenticated HTTP pings per wave, with three waves starting five seconds apart. A separate task called the internal nearby query during the run using a 500 m radius. The test used the default 60-second heartbeat window, isolated PostgreSQL 17 and Redis 7.4 containers, and the loopback app server. HTTP latency includes authentication, the PostgreSQL identity read, Redis scripting and client/server scheduling.

| Metric | Observed |
| --- | ---: |
| Attempted rider pings | 300 |
| Completed HTTP responses | 300 |
| Ping errors | 0 |
| Ping latency p50 | 133.87 ms |
| Ping latency p95 | 192.17 ms |
| Nearby queries | 268 |
| Nearby queries started while pings were in flight | 13 |
| Nearby query errors | 0 |

The final Redis index and heartbeat set each held 100 distinct riders. The nearby query included all 100, and each stored position matched its last wave at GEO precision. This was a short local check with synchronized request bursts and no public network or dispatch workload.

To rerun the benchmark case independently, use the same Java and Docker settings above.

```powershell
.\mvnw.cmd -o -B -ntp '-Dit.test=RiderLocationIT#qualifies100RidersPingingEveryFiveSecondsAlongsideNearbySearches' verify
```

[Rider integration results](../target/failsafe-reports/com.tomato.live.rider.RiderLocationIT.txt) · [Rider unit results](../target/surefire-reports/com.tomato.live.rider.RiderLocationsTest.txt)

Postman UI and the external evaluator remain manual qualification steps. Suggested commit message is `Implement rider location ingestion and online presence`. [Manual Postman guide](phase-5-postman.md)

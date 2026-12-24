# Phase 7 implementation report

This report records the Phase 7 baseline. The current tracking contract and retention rules are in the [Phase 7.1 report](phase-7.1-report.md).

## Architecture

`GET /api/orders/{id}/track` streams full order tracking snapshots as SSE. Spring Security authenticates the bearer JWT and limits subscriptions to customers. The tracking service checks the order's customer UUID before opening the response or querying live rider data. Wrong role or ownership returns a structured HTTP 403. Missing or invalid JWT, malformed order ID and unknown order return 401, 400 and 404 in the existing JSON error format. A valid owner receives a structured 503 if the instance has no free tracking slot.

PostgreSQL provides order status, the restaurant and delivery coordinates, and the assigned rider in one statement. The join includes only `ACCEPTED` and `COMPLETED` offers, so a pending offer has no visible rider. Reading both tables in a single statement keeps the order and assignment consistent with the same committed PostgreSQL view even during transitions. Redis supplies live coordinates and freshness for each distinct assigned rider. Both reads use the existing sources of truth and perform no writes. The existing migrations and PostgreSQL constraints are sufficient.

One scheduler per application instance batches active streams by order. Each tick reads the current states in one SQL query and at most one batched Redis script call, then serializes a changed snapshot once for all subscribers to its order. Redis checks the heartbeat and GEO coordinates together against one Redis clock value. Initial subscriptions each read their own current snapshot after checking ownership. Idle instances skip the tracking queries. The polling interval avoids a second event pipeline and allows updates after a heartbeat expires even if nobody sends a new request. Every event represents a current snapshot, so updates between polls or while a socket is backed up can be coalesced.

## Event contract

Every event has name `tracking` and one JSON data line. The stream begins with a fresh snapshot and sends another whenever a visible field changes. Keepalives are SSE comments.

```text
event: tracking
data: {"order_id":"4d341161-0561-42b8-89dd-7e0c8126ebbb","status":"PICKED_UP","rider_id":"361bfa24-0f99-4f66-88b0-1fada6dfa5e6","rider_location":{"lat":28.4744,"lng":77.504},"rider_online":true,"eta_seconds":480}

```

| Field | Type and nullability |
| --- | --- |
| `order_id` | Required UUID string. |
| `status` | Required lifecycle status string. |
| `rider_id` | UUID string of the rider on an accepted or completed assignment, or null. |
| `rider_location` | Object with numeric `lat` and `lng` in decimal degrees, or null. |
| `rider_online` | Boolean while the active rider's presence is known, or null. |
| `eta_seconds` | Integer seconds greater than or equal to zero, or null. |

`DELIVERED` and `CANCELLED` produce a final snapshot and end the stream. Delivered orders retain the completed rider UUID, show zero ETA and no live rider position or presence. Cancelled orders show null ETA. A reconnect, including after a terminal state, receives the latest snapshot. The endpoint has no historical replay or event cursor.

## ETA and rider presence

Haversine uses a spherical Earth radius of 6,371,000 meters. ETA is `ceil(total_distance_meters / (speed_km_h / 3.6))`. On `READY` with a live assignment, total distance is rider to restaurant plus restaurant to delivery. On `PICKED_UP` it is rider to delivery. Coincident points have zero distance and missing live data yields a null estimate. `TOMATO_TRACKING_ETA_SPEED_KMH` defaults to 20 and accepts finite values from 0.1 to 150. This geographical estimate omits road-network distance, traffic, restaurant handoff time and other stops.

When a healthy Redis read finds no fresh record for an active assignment, the stream reports `rider_online:false` with null position and ETA. The existing `TOMATO_RIDER_HEARTBEAT_TIMEOUT_SECONDS` sets the cutoff, default 60 seconds. Fresh coordinates reflect Redis GEO's quantized position. A failed Redis read reports null presence, position and ETA for that span while the PostgreSQL state remains available. A later successful read automatically restores live tracking if the heartbeat is fresh. The accepted assignment and its occupied capacity remain recorded during both offline and outage periods. [Redis GEOPOS](https://redis.io/docs/latest/commands/geopos/)

## Connection lifecycle

Streams use Servlet asynchronous processing with `WriteListener` and readiness checks before socket writes and flushes. An idle stream has no dedicated thread. A subscription can retain its initial frame and one coalesced update, with at most one scheduled writer. The final frame has priority over pending updates and the server waits for it to flush before completing a writable stream. The poll runs on its own scheduler. If a PostgreSQL refresh fails, the scheduler retries on the next tick and can continue sending keepalives after the failed query returns. [Jakarta Servlet specification](https://jakarta.ee/specifications/servlet/6.1/jakarta-servlet-spec-6.1.html)

| Setting | Default |
| --- | --- |
| `TOMATO_TRACKING_MAX_CONNECTIONS` | 512 open streams per instance |
| `TOMATO_TRACKING_POLL_MILLIS` | 1,000 ms between refreshes |
| `TOMATO_TRACKING_KEEPALIVE_SECONDS` | Keepalive after roughly 10 seconds of idle time when the poll is healthy |
| `TOMATO_TRACKING_LIFETIME_SECONDS` | 300 seconds, capped by the JWT expiration timestamp |

The registry releases the slot on normal completion, timeout, container error or detected disconnection. A dropped TCP connection can remain registered until an attempted write or the timeout exposes it. The controller uses the existing signed JWT subject and never places the token in the URL or application logs. For browser clients, read the stream using `fetch` with the Bearer header and an SSE parser. On a nonterminal close, reconnect with backoff and reauthenticate. Native `EventSource` only exposes a credentials option and cannot attach the custom Bearer header. [EventSource constructor](https://developer.mozilla.org/en-US/docs/Web/API/EventSource/EventSource)

## Changed files

| Files | Purpose |
| --- | --- |
| `tracking/TrackingController.java`, `TrackingSnapshot.java` | HTTP contract, OpenAPI and event payload |
| `tracking/TrackingSnapshots.java`, `EtaEstimator.java` | Committed projection, Redis presence and geographic ETA |
| `tracking/TrackingStreams.java`, `TrackingSubscription.java`, `TrackingSettings.java` | Shared refreshes, connection bounds, nonblocking delivery and configuration |
| `rider/RiderLocations.java`, `redis/rider-location-read.lua` | Reused Redis freshness lookup with batched coordinates |
| `application.yml`, `compose.yaml`, `.env.example` | Tracking settings and Compose wiring |
| `EtaEstimatorTest.java`, `TrackingSubscriptionTest.java`, `TrackingIT.java` | ETA, backpressure and HTTP integration coverage |
| `README.md`, `docs/phase-7-report.md`, `docs/phase-7-postman.md` | API contract, results and manual procedures |

## Qualification

`.\mvnw.cmd -o -B -ntp verify` completed successfully with 15 unit tests and 79 integration tests. All 94 passed with zero failures, errors or skips.

The integration tests use a real HTTP server with disposable PostgreSQL 17 and Redis 7.4 containers. They cover bearer and ownership errors, the generated OpenAPI response types, initial tracking, committed status updates, accepted-only assignment, position and ETA updates, cutoff-based inactivity, Redis pause and recovery, terminal delivery, disconnect cleanup, connection caps, reconnection, and JWT expiry. The ETA and nonblocking backpressure tests cover mathematical edge cases, frame coalescing and terminal flush.

Compose configuration validated with `.env.example`. A fresh app image ran in an isolated Compose project with generated local credentials. `curl.exe -N` received `PLACED` while the request was open, then `CANCELLED` with a null ETA and normal end of stream. Readiness returned `UP` and an unauthenticated stream request returned 401. The disposable project containers and volume were removed after the check.

The local smoke exercises six riders, twelve assigned orders, and 24 simultaneous streams at the default 1-second poll delay. It measures the time from starting each wave of six concurrent ping requests until each subscriber parses its position update. Three waves generate 18 pings and 72 measured arrivals. Cleanup measures the interval from closing all client streams through observing zero registered connections. The suite uses a 1-second keepalive to shorten disconnect checks.

| Smoke measurement | Final full-suite run |
| --- | ---: |
| Peak active streams | 24 |
| Movement updates received | 72 of 72 |
| Request or stream errors | 0 |
| Update latency, median | 1,038 ms |
| Update latency, 95th percentile | 1,054 ms |
| Update latency, maximum | 1,058 ms |
| Active streams after cleanup | 0 |
| Cleanup time | 2,115 ms |

## Deferred work and limits

Polling trades source load and update granularity for a simple shared refresh. Batch reads and one latest pending frame per stream bound the application work, while an unhealthy datastore can delay a tick. Network interruption, expired authentication and exhausted connection lifetime can prevent final delivery to an individual client. The client can reconnect for the current terminal state when authorized. The smoke is local and does not establish production capacity or proxy behaviour. Deployment, frontend integration, road-aware ETA, reassignment after acceptance, and replay remain outside this implementation.

Run the same suite with `.\mvnw.cmd -o -B -ntp verify` when the Maven dependencies are cached and the Docker engine is available. For manual verification with an isolated Compose project use the [Postman and Windows curl guide](phase-7-postman.md).

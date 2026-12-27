# Tomato Live architecture

**India AI Open buildathon · Architecture and walkthrough reference**

Implementation reviewed on `main` at `5e9db46`. [Live demonstration and API documentation](README.md#live-demonstration)

## 1. System overview

Tomato's brief describes 50,000 daily orders in one city. Once a restaurant marks an order ready, the system must offer it to the nearest eligible rider within seconds, keep each order with at most one rider, and respect rider capacity even under concurrent dispatch. A customer can follow the assigned rider and ETA and ask support about the order using evidence from that order. The evaluator API is the primary contract. The browser UI also provides a complete demonstration.

The backend is a **modular monolith**. One Spring Boot process serves HTTP and SSE and runs the scheduled dispatch worker and optional Simulator. Module boundaries follow the business flow. PostgreSQL transactions span the order, payment and dispatch operations that need to commit together.

| Technology | Role and rationale |
| --- | --- |
| Java 21, Spring Boot 4.2.1, Spring MVC and Spring Security | One deployable with typed request validation, bearer JWT authorization and transaction management. Virtual threads run bounded dispatch batches and the server-side Simulator. |
| PostgreSQL 17, Hibernate/JPA, JDBC and Flyway | Durable orders, payments, dispatch and demo run records. Legacy actor and order entities use JPA. Qualified JDBC covers dispatch, payment and demo data paths that need explicit locks, scopes or queries. Flyway owns the schema histories. |
| Redis 7.4 and Lua | GEO queries, heartbeats, last-known points and short-lived dispatch signals. Lua groups related cache operations and applies the Simulator write permit. |
| React 19, TypeScript and Vite | Browser workspaces for Customer, Restaurant, Rider, Admin and the scoped Simulator. The frontend consumes the real API, including fetch-based SSE with bearer headers. |
| Optional Gemini via the OpenAI-compatible API | Composes approved support lines using read-only tools. Deterministic support remains available when inference is disabled, fails or reaches a limit. The model name and endpoint are runtime configuration. |
| Docker Compose, Testcontainers and Playwright | Compose packages the runtime services. Backend and Chrome qualification use disposable PostgreSQL and Redis, with the browser stack isolated in its own project. |

[Build configuration](pom.xml) · [Runtime defaults](src/main/resources/application.yml) · [API workflows](docs/phase-10-guide.md)

## 2. Architecture diagrams

### Deployment and trust boundaries

The diagram shows the owner-reported live topology. The repository contains the Vite app and Compose stack. The hosted Vercel routing and Nginx configuration are operational settings. Where the frontend is hosted separately, its public API prefix or hosting proxy must resolve to the API origin. The Vite proxy in the repository applies to local dev and preview.

```mermaid
flowchart LR
    B["Evaluator browser"]
    V["Vercel<br/>React and Vite static build"]
    subgraph EC2["AWS EC2 · single host"]
        N["Nginx<br/>HTTPS termination and reverse proxy"]
        subgraph Compose["Docker Compose"]
            A["Spring Boot<br/>HTTP, SSE and background workers"]
            P[("PostgreSQL")]
            R[("Redis")]
        end
    end
    G["Gemini<br/>optional provider"]
    B -->|HTTPS static assets| V
    B -->|HTTPS API and SSE via API origin or hosting proxy| N
    N -->|HTTP to host loopback app port| A
    A -->|JDBC| P
    A -->|GEO, heartbeat and queue signals| R
    A -->|HTTPS Chat Completions| G
```

### Spring Boot modules

```mermaid
flowchart LR
    Client["Browser or evaluator API client"]
    Security["Auth, actor roles and demo admission"]
    Orders["Orders and lifecycle"]
    Payments["Signed payment ingress"]
    Dispatch["Dispatch scheduler and transactions"]
    Riders["Rider location and presence"]
    Tracking["Tracking snapshots and SSE"]
    Support["Support evidence and answer validation"]
    Simulation["Simulator coordinator, workload and audit"]
    PG[("PostgreSQL<br/>tomato and tomato_demo")]
    Redis[("Redis<br/>legacy and scoped namespaces")]
    Gemini["Gemini · optional"]
    Client --> Security
    Client -->|Signed mock webhook| Payments
    Security --> Orders
    Security --> Riders
    Security --> Tracking
    Security --> Support
    Security --> Simulation
    Orders -->|READY commits job| PG
    Payments -->|Order lock and persisted amount| PG
    Dispatch -->|Due jobs, offers and capacity| PG
    Dispatch -->|Signals and nearby riders| Redis
    Riders --> Redis
    Tracking -->|Committed order and assignment| PG
    Tracking -->|Presence and position| Redis
    Support -->|Owned order and dispatch facts| PG
    Support -->|Shared tracking projection| Tracking
    Support -->|Bounded inference| Gemini
    Simulation -->|Shared domain services| Orders
    Simulation -->|Signed test payment| Payments
    Simulation -->|Timings, routes and offer handling| Dispatch
    Simulation -->|Movement| Riders
    Simulation -->|Loopback SSE samples| Tracking
    Simulation -->|Representative queries| Support
    Simulation -->|Reports and scoped SQL audit| PG
```

### Asynchronous dispatch

```mermaid
sequenceDiagram
    actor Kitchen as Restaurant
    participant API as Order API
    participant PG as PostgreSQL
    participant W as Dispatch worker
    participant R as Redis
    actor Rider
    Kitchen->>API: POST order status READY
    API->>PG: Lock order, transition and insert dispatch job in one transaction
    PG-->>API: Commit
    API-->>Kitchen: READY
    W->>PG: Poll due jobs
    W->>R: Publish and pop due-order signals
    W->>PG: Recheck READY and due work, expire elapsed offer
    W->>R: GEOSEARCH by distance and check fresh heartbeat
    W->>PG: Lock order then rider, recheck and insert PENDING offer
    Rider->>API: GET own offers
    API-->>Rider: Actionable offers
    Rider->>API: POST accept offer
    API->>PG: Lock order then rider, recheck deadline and capacity
    alt Valid acceptance
        PG-->>API: Commit ACCEPTED offer and remove job
        API-->>Rider: Assignment
    else Offer deadline passed
        API-->>Rider: 409 OFFER_EXPIRED
        W->>PG: Reoffer on next due attempt
    end
```

### Order lifecycle and payment gate

```mermaid
stateDiagram-v2
    [*] --> PLACED: Customer creates order
    PLACED --> ACCEPTED: Restaurant accepts after verified payment
    PLACED --> CANCELLED: Owning customer or restaurant
    ACCEPTED --> CANCELLED: Owning restaurant
    ACCEPTED --> READY: Restaurant marks ready and commits dispatch job
    READY --> PICKED_UP: Assigned rider confirms pickup
    PICKED_UP --> DELIVERED: Assigned rider confirms delivery
    DELIVERED --> [*]
    CANCELLED --> [*]
    note right of PLACED
        Signed payment stores one verified payment.
        The order stays PLACED until restaurant acceptance.
    end note
    note right of READY
        Rider acceptance changes the offer to ACCEPTED.
        The order stays READY until pickup.
    end note
```

### Live tracking and support evidence

```mermaid
sequenceDiagram
    actor Customer
    participant SSE as Tracking SSE
    participant Support as Support service
    participant PG as PostgreSQL
    participant Projection as Tracking projection
    participant Redis
    participant AI as Optional Gemini
    Customer->>SSE: GET owned order track with bearer token
    SSE->>PG: Authorize owner, read current order and assignment
    SSE->>Projection: Resolve rider view and ETA
    Projection->>Redis: Batched presence and position lookup
    SSE-->>Customer: Initial snapshot
    loop Changed snapshots until terminal event or disconnect
        SSE->>PG: Batch refresh by scope and order
        SSE->>Projection: Refresh live or last-known rider evidence
        SSE-->>Customer: Updated snapshot or keepalive
    end
    Customer->>Support: POST question and order ID
    Support->>PG: Read owned order, payment and dispatch facts
    Support->>Projection: Read rider freshness and ETA
    Support->>Support: Build classification and approved evidence lines
    opt Inference enabled and within limits
        Support->>AI: Question and allowlisted tools
        AI-->>Support: Tool calls and final answer
        Support->>Support: Validate answer against server-authored lines
    end
    Support-->>Customer: Point-in-time answer, evidence timestamp and response mode
```

The public contract includes `POST /api/orders` with `Idempotency-Key`, `GET /api/orders/{id}`, `POST /api/orders/{id}/status`, `GET /api/orders/{id}/track`, rider location and offer routes under `/api/riders/{id}`, `POST /api/support/ask`, the opt-in `POST /api/eval/actors` hook, and `POST /api/payments/webhook`. Swagger is served at `/docs`. Scoped business routes use `/api/demo` with a separate JWT realm. [API workflows](README.md#test-authentication-and-actor-provisioning)

## 3. Data model

Each schema has its own Flyway history, `flyway_schema_history`. `tomato` uses V1–V5. The demo backend uses `tomato_demo` V1–V3 in the same PostgreSQL database and connection pool. Demo SQL uses qualified table names and bound scope IDs. Relationships below omit Flyway metadata and the standalone admission lock row.

```mermaid
erDiagram
    LEGACY_ACTORS ||--o{ LEGACY_ORDERS : "customer or restaurant"
    LEGACY_ACTORS ||--o{ LEGACY_OFFERS : "rider"
    LEGACY_ORDERS ||--o| LEGACY_PAYMENTS : "verifies"
    LEGACY_ORDERS ||--o| LEGACY_JOBS : "queues"
    LEGACY_ORDERS ||--o{ LEGACY_OFFERS : "offer history"
    DEMO_SESSIONS ||--|{ DEMO_SCOPES : "manual scope and run scopes"
    DEMO_SESSIONS ||--o{ SIMULATION_RUNS : "owns"
    SIMULATION_RUNS |o--o| DEMO_SCOPES : "owns while operational"
    DEMO_SCOPES ||--o{ DEMO_ACTORS : "partitions"
    DEMO_ACTORS ||--o{ DEMO_ORDERS : "same-scope customer or restaurant"
    DEMO_ACTORS ||--o{ DEMO_OFFERS : "same-scope rider"
    DEMO_ORDERS ||--o| DEMO_PAYMENTS : "verifies"
    DEMO_ORDERS ||--o| DEMO_JOBS : "queues"
    DEMO_ORDERS ||--o{ DEMO_OFFERS : "offer history"
```

| Table | Primary key, relationships and important constraints |
| --- | --- |
| `tomato.actors` | UUID `id`. Roles CUSTOMER, RESTAURANT, RIDER and ADMIN. Capacity is positive for riders and null for other roles. Coordinates belong to restaurants and riders. |
| `tomato.orders` | UUID `id`. `customer_id` and `restaurant_id` reference actors. Unique `(customer_id, idempotency_key)`. Positive bounded decimal `total`, bounded delivery coordinates, allowed status values and `updated_at >= created_at`. Actor-role and transition checks run in the service. |
| `tomato.verified_payments` | `order_id` is both primary key and FK to orders. `event_id` is unique. Positive amount and `verified_at`. |
| `tomato.dispatch_jobs` | `order_id` is both primary key and FK to orders. `ready_at`, `due_at` and positive `retry_round`. The due-time index supports polling. |
| `tomato.dispatch_offers` | UUID `id` with order and rider FKs. Unique `(order_id, retry_round, rider_id)`. Partial unique index on `order_id` for PENDING, ACCEPTED or COMPLETED. State checks bind `accepted_at` and `resolved_at` to the appropriate statuses and require any acceptance to precede expiry. |
| `tomato_demo.demo_sessions` | UUID `id`, creation and expiry timestamps, and `ai_requested`. Expiry must follow creation. |
| `tomato_demo.admission` | Boolean `singleton` primary key constrained to true. This row serializes admission checks. |
| `tomato_demo.execution_scopes` | UUID `id`, FK `session_id` and optional composite FK `(simulation_run_id, session_id)` to the owning run. Partial index enforces at most one manual scope per session. Manual limit is 32 orders. A run scope ID equals its run ID and its configured limit is between 1 and 300. |
| `tomato_demo.actors` | UUID `id`, `scope_id` FK and unique `(scope_id, id)`. Scoped roles are CUSTOMER, RESTAURANT and RIDER. Rider capacity is 1–4. Restaurant and rider positions fit Redis GEO bounds. |
| `tomato_demo.orders` | UUID `id`, unique `(scope_id, id)` and unique `(customer_id, idempotency_key)`. Composite actor FKs include scope for both customer and restaurant. Order totals, coordinates, status and timestamps are constrained. |
| `tomato_demo.verified_payments` and `tomato_demo.dispatch_jobs` | `order_id` primary key in each. Composite `(scope_id, order_id)` FK to the demo order. Payments retain unique event IDs. Jobs retain due times and retry rounds. |
| `tomato_demo.dispatch_offers` | UUID `id`. Composite order and rider FKs contain `scope_id`. The per-round uniqueness, partial unique order index and timestamp/status checks mirror the legacy offer constraints. |
| `tomato_demo.simulation_runs` | UUID `id` and FK `session_id`. Unique `(session_id, request_id)` for start retries and `(id, session_id)` for scope ownership. Stores the fixed profile, AI preference, state, terminal intent, lease, deadline, JSONB progress/report and cleanup bookkeeping. A partial unique index over a constant admits one row with `cleaned_at IS NULL` across the database. |

Assignment lives in `dispatch_offers`. The API derives `rider_id` from an accepted or completed offer. The order row has neither an assignment column nor a promised delivery time.

[Legacy migrations](src/main/resources/db/migration) · [Demo migrations](src/main/resources/db/demo-migration)

### Redis and process memory

| Redis data | Key(s) | Lifetime and responsibility |
| --- | --- | --- |
| Rider GEO index and heartbeat sorted set | Legacy `tomato:rider:{locations}:geo` and `tomato:rider:{locations}:heartbeat`. Demo `tomato:demo:{scope-id}:geo` and `tomato:demo:{scope-id}:heartbeat`. | Lua records position and a Redis-server heartbeat. Freshness defaults to **60 seconds**. Reads exclude stale entries even before cleanup. Legacy indexes have no whole-key TTL and stale members are purged in bounded batches. Demo index TTL is refreshed on writes and uses the last-known retention setting. |
| Last-known rider point | `tomato:rider:{locations}:last:{riderId}` or `tomato:demo:{scope-id}:last:{riderId}` | Per-rider string with timestamp and coordinates, default **24 hours**. A stale point supports tracking but confers neither dispatch eligibility nor an ETA. |
| Dispatch signals | `tomato:dispatch:ready` or `tomato:demo:{scope-id}:ready` | Sorted set keyed by order UUID and scored by due time. Demo keys expire after **5 minutes**. Legacy signals are popped and have no configured whole-key TTL. Due jobs remain in PostgreSQL until resolved. |
| Simulator write permit | `tomato:demo:{scope-id}:simulation-permit` | An open permit gates scoped Redis writes. Cleanup writes a closed permit and deletes known operational keys atomically. Open and closed markers each have a **7-minute TTL** from creation. |

SQL owns durable state. A Redis restart or eviction can lose positions, presence and signals. The SSE registry, current support request context and browser credentials are in memory. Support responses are point-in-time results and are not stored in a support-history table.

[Redis scripts](src/main/resources/redis) · [Rider location implementation](src/main/java/com/tomato/live/rider/RiderLocations.java) · [Dispatch worker](src/main/java/com/tomato/live/dispatch/DispatchWorker.java)

## 4. Correctness and concurrency

**Idempotent placement.** The client sends one key per logical order. The scoped customer and stored key identify the replay. PostgreSQL uniqueness and `INSERT ... ON CONFLICT DO NOTHING` settle concurrent equivalent requests. The service compares restaurant, total and both delivery coordinates against the committed row. The original creation returns `201`, an equivalent replay `200` with the same order ID, and a changed payload `409 IDEMPOTENCY_CONFLICT`. Demo creation also locks the scope row to enforce its distinct-order quota.

**Signed payment.** The webhook checks the single `X-Signature` header, the timestamp window (default ±300 seconds), and HMAC-SHA256 of the Unix timestamp, a dot, and the original body bytes. Verification uses a constant-time digest comparison. The payment transaction locks the order, checks that a new payment is payable and compares the amount to the persisted total. The primary key and unique event ID prevent duplicate effects. A valid equivalent repeat returns the prior result. Invalid signatures, timestamp failures and conflicting events are rejected. The demo action produces a stable per-scope/per-order test event on the server, signs it with the separate demo secret and uses the same verification and transactional application. There is no payment-driven order transition.

**Order and dispatch transactions.** Mutation paths use short PostgreSQL transactions. Restaurant acceptance checks for a verified payment while holding the order lock. READY creates its durable job in the same transaction. Dispatch preparation locks the order and checks that the current job is still due. Redis position reads happen outside offer-reservation transactions. Reservation, acceptance and completion take the order-row lock before the rider-row lock. Dispatch and demo JDBC use `FOR NO KEY UPDATE` on the protected business rows. Order reads can use a read-only repeatable-read snapshot. [Order service](src/main/java/com/tomato/live/order/OrderService.java) · [Payment service](src/main/java/com/tomato/live/payment/PaymentService.java) · [Dispatch transactions](src/main/java/com/tomato/live/dispatch/DispatchTransactions.java)

**Eligibility and capacity.** The worker asks Redis for riders by distance from the restaurant within a configurable radius (default 3,000 m). It filters stale heartbeats and previously tried riders in the current round, checks SQL capacity and rechecks the candidate's point and heartbeat before reserving. The locked capacity check counts unexpired pending reservations plus accepted assignments still in progress. Converting a pending offer to accepted consumes the existing slot. New reservations require a free slot. Delivery completes the accepted offer and releases capacity. The partial unique order index and order lock prevent a second simultaneous or completed assignment. [Dispatch settings](src/main/resources/application.yml) · [Dispatch implementation and tests](docs/phase-6-report.md)

**Acceptance after timeout.** The default offer window is 30 seconds. The acceptance transaction checks the database clock after acquiring the relevant locks, so an HTTP request sent before expiry can still receive `409 OFFER_EXPIRED` if it acquired the lock too late. The worker marks expired pending offers and offers to the next eligible rider, or reschedules the job when none is available. An already accepted offer is safely replayable by its rider.

**Redis outage and restart.** Redis signals can be recreated from committed due rows, including after a signal was popped but processing stopped. Existing offers and assignments remain in PostgreSQL. Redis outage defers matching and can make location writes return `503`. Riders regain fresh eligibility on valid pings once Redis is available. The recovery tests cover lost signals, expirations, retry and restart. [Rider ingestion](docs/phase-5-report.md) · [Dispatch recovery](docs/phase-6-report.md) · [Concurrency qualification](docs/phase-9-report.md#concurrency-and-recovery-profile-d)

## 5. Live tracking and AI support

**SSE lifecycle.** A customer bearer token and order ownership are checked before opening the stream. The first `tracking` event is a current snapshot. A scheduler groups subscriptions by scope and order, re-reads committed facts in batches and looks up relevant riders in Redis. It publishes changed snapshots on a default **1-second** refresh and sends keepalive comments after **10 seconds** of inactivity. The default cap is **512 connections per process**, with a **300-second** lifetime bounded by token expiry. A terminal event closes the stream. The browser reconnects for a fresh snapshot without an event replay cursor. [Tracking implementation](src/main/java/com/tomato/live/tracking/TrackingStreams.java) · [Phase 7 tracking contract](docs/phase-7-report.md)

**Presence and ETA.** A fresh ping makes the position live. If Redis is responding and the assigned rider is offline, an unexpired last-known point carries its original timestamp without a live ETA. During Redis unavailability, presence becomes unknown and location is unavailable, while PostgreSQL still supplies status and assignment. Before pickup the estimator sums the rider-to-restaurant and restaurant-to-destination great-circle distances. After pickup it uses rider-to-destination. It divides by configured speed (default **20 km/h**) and rounds up to seconds. Delivery returns ETA zero and hides the rider point. Cancellation has no ETA. [Tracking resilience](docs/phase-7.1-report.md) · [ETA estimator](src/main/java/com/tomato/live/tracking/EtaEstimator.java)

**Support grounding.** Customer support accepts an owned `order_id` and a question. One scoped SQL read establishes committed order, payment and offer facts, with the shared tracking projection supplying rider freshness and ETA. Evidence is cached within the individual support request. The role and order scope are established before provider access. The provider may request four allowlisted tools, each with an empty JSON object.

| Tool | Evidence |
| --- | --- |
| `get_order_status` | Lifecycle state, payment verification and order timestamps |
| `get_dispatch_status` | Current offer or assignment state |
| `get_tracking_snapshot` | Assignment, presence, location freshness, point timestamp and ETA |
| `classify_delay` | Deterministic fulfilment stage, observed impediment and server-approved answer lines |

Classification can distinguish an expired offer, stale or missing position, and unavailable tracking. The API returns `NO_PROMISED_DEADLINE` for lateness. A single position cannot establish movement.

**Inference and fallback.** Valid AI output must include every required evidence line and use only server-approved lines after invoking `classify_delay`. Runtime limits include a default 15-second deadline, 3 tool rounds and 8 concurrent model flows, with up to 8 tool calls and a 32 KiB response cap. The Gemini adapter preserves a bounded `extra_content.google.thought_signature` on its originating assistant tool call across exchanges. When inference is disabled, saturated, unavailable or fails validation, the same evidence produces the deterministic `FALLBACK` response. The response includes `response_mode` and `evidence_at`. Fixed diagnostic categories classify failures without logging the provider payload or signing values. [Support tool implementation](src/main/java/com/tomato/live/support/SupportTools.java) · [Support and Gemini qualification](docs/phase-8-report.md)

**Historical answers.** The browser labels the original answer historical if newer data for that same order show a later lifecycle state or an assignment that was missing from the answer. It retains the original text and timestamp and offers an explicit re-ask. Delayed replies are discarded when the active customer session or order changes. The live tracking refresh does not trigger automatic inference. [Phase 10.1 evidence handling](docs/phase-10-report.md#phase-101-support-evidence) · [Frontend historical-response logic](frontend/src/support-evidence.ts)

## 6. Demonstration and Simulator

**Admission and isolation.** `POST /api/demo/sessions` accepts the invitation through `X-Demo-Invitation` and issues a restricted Admin JWT with a separate issuer, audience and signing configuration from legacy. The demo decoder checks persisted session expiry and scope membership. Admin can provision actors once, inspect its orders and simulate payment. Customer, Restaurant and Rider actions still apply ownership checks. Manual defaults are 60 minutes, 12 active and 128 retained sessions, up to 8 actors per role, and 32 distinct orders per manual scope. Browser grants live in tab memory. The legacy evaluator hook, global CLI Admin and legacy signed webhook form a separate authorization realm.

**Simulator workloads.** Only the owning restricted Admin can start, inspect or cancel a run under `/api/demo/simulations`. The Simulator enable flag, demo backend and invitation admission are separately configured and default off. Runs receive server-generated IDs and a distinct execution scope, leaving manual quotas intact. They use the same actor persistence, lifecycle, signed payment, dispatch, location and support services. Up to four sampled tracking clients open real loopback SSE with a tracking-only token. The browser may leave the workspace while the server continues running.

| Profile | Riders | Restaurants | Customers | Orders | Submission window |
| --- | ---: | ---: | ---: | ---: | ---: |
| Smoke | 6 | 2 | 4 | 8 | 4 s |
| G2 | 100 | 20 | 40 | 200 | 60 s |
| Evaluation | 100 | 20 | 50 | 300 | 120 s |
| Stress | 100 | 20 | 50 | 300 | 30 s |

Rider capacity is two. The synthetic routes interpolate movement at 20 km/h with a five-second heartbeat and about 1.5 seconds between offer polls. Restaurant preparation is 2–6 seconds. The first order exercises equivalent create, payment and offer replays. Arbitrary workload sizes are outside the API.

**Cancellation, recovery and cleanup.**

1. A unique database slot holds one uncleared run. The worker claims QUEUED as RUNNING with a server worker UUID, renews a 30-second lease, and works until the earlier of the six-minute deadline or session expiry.
2. Cancellation competes with completion on the same row. Worker commands and dispatch transactions check the run fence, and Lua checks the Redis permit for simulation writes. Restart recovery can classify an abandoned run as INTERRUPTED and audit its committed work. Session expiry cancels an active run and removes grant access. The server keeps its partial report.
3. FINALIZING fences operational work before a read-only repeatable-read audit of SQL facts. The audit checks lifecycle counts, correct payment totals and uniqueness, unique assignment, outstanding work and peak occupancy reconstructed from offer history. It commits the final or partial report before cleanup.
4. Cleanup closes the Redis permit and removes that run's queue, GEO, heartbeat and per-rider last-known keys. SQL deletes the run-owned offers, jobs, payments, orders, actors and scope in foreign-key order. Cleanup failures retry while the slot stays occupied. The status marks verified cleanup only after the Redis and SQL checks. Manual and legacy data and persisted reports remain available to their authorized callers.

**Scoped AI preferences.** The manual Admin preference is stored on the session and defaults to permitting a globally configured provider. A Simulator run defaults to deterministic mode and freezes its opt-in at start. Even with opt-in, it makes at most three representative support requests under the existing global provider, concurrency and deadline limits. Reports expose actual AI and fallback counts. [Scoped browser walkthrough](docs/phase-10-guide.md#run-the-simulator) · [Simulator design, rollback and qualification](docs/phase-10.2c-report.md)

## 7. Architectural trade-offs

| Decision | Benefit and cost |
| --- | --- |
| Modular monolith / microservices | A single process and transaction manager make READY-to-job and delivery-to-capacity atomic. One deployment is straightforward to operate. API, worker and tracking still share resources and require coordinated scale-out. |
| PostgreSQL / Redis | PostgreSQL enforces durable relational facts, uniqueness and capacity. Redis offers inexpensive location writes and distance queries. The two stores observe separate clocks and snapshots, so eligibility is rechecked and tracking can degrade during Redis outage. |
| Durable jobs / Redis queue signals | Persisting the job alongside READY prevents losing dispatch intent when Redis is down. A sorted-set signal is cheap to distribute but can be lost on pop or cache restart. SQL polling and transaction rechecks allow safe re-publication. |
| SSE / WebSocket | Tracking is server-to-customer, so SSE fits HTTP, keepalives and snapshot reconnects. Rider and order commands use separate REST calls. SSE connections consume per-process slots and require a proxy that streams without buffering. WebSocket becomes useful for bidirectional low-latency traffic. |
| Polling / event-driven updates | Periodic SQL dispatch and batched tracking reads keep recovery simple. Default polling adds up to roughly one interval of observation delay in ordinary conditions and can coalesce intermediate updates. A larger deployment could publish committed events from an outbox and keep snapshot-based recovery. |
| Separate demo schema / shared scoped tables | A separate schema preserves exact legacy queries and migrations for rollback. Composite FKs and explicit scope filtering isolate sessions inside demo. The cost is duplicate table structures and adapter coverage. Shared scoped tables would demand populated-table migrations and a scope-aware rollback binary. |
| Single instance / horizontal scaling | One process on one host simplifies routing and monitoring. SQL locks and uniqueness protect conflicting writes across transactions, but they are only part of a scale-out design. Multiple instances would need qualification of scheduler load, pool limits, SSE fan-out, Redis behavior and recovery during rolling updates. |
| Straight-line / road-network ETA | Great-circle distance at fixed speed is predictable and cheap. Road routing, traffic, restaurant handoff and rider batching can make real arrival times differ substantially. A road ETA service adds routing data, caching, costs and a failure mode. |

## 8. Deployment and performance evidence

**Reported live deployment.** The frontend is hosted on Vercel. The API is served over HTTPS through Nginx on an AWS EC2 `t3.small` with **2 vCPU, 2 GiB RAM and 2 GiB swap**. The documented Docker Compose setup uses a Java 21 app image, PostgreSQL with a named volume, Redis on the container network, and a host-loopback application port. Nginx terminates TLS and forwards API and SSE traffic. Keep bearer and invitation headers, raw webhook bytes and unbuffered `text/event-stream` responses intact. The README provides the public frontend and API docs URLs. EC2 sizing, TLS termination and the hosted routing describe the reported operational topology. [Live README](README.md#live-demonstration) · [Compose topology](compose.yaml) · [Hosting requirements](docs/phase-10-guide.md#prepare-same-origin-hosting)

**Reported AWS result.** The project owner reported four AWS qualification workloads totaling **808 delivered orders**, with **zero duplicate assignments, zero historical capacity violations and zero outstanding dispatch jobs**. Raw AWS workload results and latency series are absent from the tracked phase reports. The following latency measurements come from the local qualification reports.

| Local qualification | Delivered | READY to first offer p95 | READY to assignment p95 | Tracking propagation p95 |
| --- | ---: | ---: | ---: | ---: |
| Phase 9 external HTTP, Smoke | 8/8 | 519.58 ms | 1,753.66 ms | 927.59 ms |
| Phase 9 external HTTP, G2 | 200/200 | 344.98 ms | 1,607.61 ms | 965.53 ms |
| Phase 9 external HTTP, Evaluation | 300/300 | 281.05 ms | 1,646.51 ms | 968.41 ms |
| Phase 10.2C in-process, Smoke | 8/8 | 1,694 ms observed discovery | 1,705 ms | 969 ms |
| Phase 10.2C in-process, G2 | 200/200 | 1,602 ms observed discovery | 1,614 ms | 1,008 ms |
| Phase 10.2C in-process, Evaluation | 300/300 | 1,668 ms observed discovery | 1,679 ms | 935 ms |

Phase 9 used a separate Python client to drive the public HTTP lifecycle and SSE. Its table values for first offer and assignment use PostgreSQL timestamps. Its propagation values use matched client ping-to-SSE observations. Phase 10.2C calls shared lifecycle services in process, measures READY acknowledgement to observed rider discovery or confirmed acceptance, and measures propagation from the Redis position timestamp to receipt on loopback SSE. Its discovery values include the rider's offer polling interval. Phase 7.1 separately recorded **1,058 ms p95** for an 18-ping, 24-stream local tracking fixture. [Phase 9 methodology and measurements](docs/phase-9-report.md#dispatch-and-http-latency) · [Stage C measurements](docs/phase-10.2c-report.md#final-workload-measurements) · [Phase 7.1 resilience evidence](docs/phase-7.1-report.md#qualification-and-limits)

The Phase 9 and Phase 10.2C audited profiles recorded zero duplicate assignments and zero historical capacity violations. In Stage C the peak historical occupancy was two, with zero outstanding dispatch jobs and active reservations on completion. The Stage C release report records 148 distinct backend tests, 20 frontend unit tests, 11 Chrome checks, and a rehearsal that preserved legacy, manual and simulation records across exact rollback to `898cd62` and candidate restoration. These are finite synthetic workloads and regression tests. Sustained **50,000 orders/day** capacity remains unverified. [Stage C qualification and rollback](docs/phase-10.2c-report.md#qualification-evidence)

## 9. Limitations and future improvements

- **Single-host failure domain.** App, proxy, database and cache on one EC2 host share failure and resource limits. Validate backups and restore first, then consider separating durable storage and sizing the database and cache for failover.
- **Synthetic demand.** Fixed seeds, compact delivery areas, periodic pings and simulated travel give repeatable evidence. Test longer periods with mixed arrival rates, larger delivery radii, bursty restaurants, clock skew, latency and degraded infrastructure.
- **Admission and retention.** The demo invitation grants a fresh, limited session. There is no end-user login or token recovery flow. Reload clears memory-only browser credentials. Manual rows and run reports are retained after session expiry, and retained-session and report caps apply. Add an explicit identity, revocation and retention policy for broader use.
- **Tracking and ETA.** Redis loss can erase rider position history. SSE delivers current snapshots and may coalesce changes. Add road-network and traffic-aware ETA, then qualify its accuracy against measured journeys and handoff times.
- **Scale-out and ongoing qualification.** Test coordinated multi-instance dispatch, PostgreSQL and Redis saturation, SSE connection and proxy behavior, workload recovery during rollouts and the actual target host's headroom. Stress remains exploratory. Run a sustained mixed workload and report throughput and tail latency before setting a daily production capacity target.

### Walkthrough checkpoints

- **Why can two riders never accept the same order through the supported path?** Lock and recheck the order, serialize capacity on the rider row, and enforce one current or completed offer per order in PostgreSQL.
- **What happens when a rider accepts late?** The database clock is checked after lock acquisition. A pending offer whose deadline passed returns `OFFER_EXPIRED`. The durable job permits another offer.
- **How do location writes scale?** A single Lua operation updates GEO, heartbeat and the last-known point on Redis. SQL remains responsible for offers and capacity, while tracking batches position lookups and bounds open subscriptions.

# Tomato Live

Tomato Live is a modular Spring Boot backend for order dispatch, live tracking and customer support. It provides actor provisioning, bearer JWT authentication, idempotent orders, signed payment webhooks, live rider presence, asynchronous rider assignment, and customer tracking with live ETA.

## Live Demonstration

- Frontend: https://tomato-live-phi.vercel.app
- API documentation: https://tomato-live-jv47.duckdns.org/docs
- Demo invitation code: 0934f01b0c0b68a02eae4ad1d28003711c1ba7a7b1b79b42

Enter the invitation code to start an isolated demo session.

All five workspaces are accessible through the browser.
No terminal access or real payments are required.

Demo sessions expire after 60 minutes.

## Run locally with Docker Compose

Install Docker with a running Linux container engine and Compose v2 or later. Run these commands from the project directory.

```powershell
if (-not (Test-Path -LiteralPath .env)) { Copy-Item .env.example .env }
docker compose up --build --detach --wait
docker compose logs --tail 50 app
```

On Linux or macOS, use `test -e .env || cp .env.example .env` for the first command. Compose waits for PostgreSQL and Redis before launching the app, then waits for the app's readiness endpoint. Check the following endpoints.

| Endpoint | Expected response |
| --- | --- |
| [Readiness](http://localhost:8080/actuator/health/readiness) | HTTP 200 with `{"status":"UP"}` when the app, PostgreSQL, and Redis are ready |
| [Liveness](http://localhost:8080/actuator/health/liveness) | HTTP 200 with `{"status":"UP"}` while the application is live |
| [Aggregate health](http://localhost:8080/actuator/health) | HTTP 200 with `{"status":"UP"}` when all health contributors are up |
| [Swagger UI](http://localhost:8080/docs) | Redirects to the Swagger UI |
| [OpenAPI JSON](http://localhost:8080/v3/api-docs) | OpenAPI document titled Tomato Live API |

Set `TOMATO_PORT` in `.env` if host port 8080 is in use. The app binds to host loopback through Compose. PostgreSQL and Redis are reachable by service name within the Compose network. The PostgreSQL named volume persists across `docker compose down` and subsequent starts. Use `docker compose down` to stop the stack. Redis is disposable in this local configuration.

If Docker Desktop is running but the CLI cannot connect, inspect `docker context ls` and check `DOCKER_HOST`. On the Windows host used for verification, `docker --context desktop-linux compose up --build --detach --wait` selected the working engine. Use the same context for subsequent Compose commands. The Maven verification shell used `$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine'` so Testcontainers could reach that engine.

## Build and verify

Install a Java 21 JDK and point `JAVA_HOME` at it. The Maven Wrapper downloads Maven 3.9.16 on first use. Integration tests require a running Docker engine and access to the configured container images. The suite starts its own PostgreSQL and Redis on ephemeral host ports.

```powershell
.\mvnw.cmd --version
.\mvnw.cmd -B -ntp package
.\mvnw.cmd -B -ntp verify
```

Use `sh ./mvnw` in place of `.\mvnw.cmd` on Linux or macOS. `package` produces `target/tomato-live-0.1.0-SNAPSHOT.jar`. `verify` runs the Failsafe suite and writes results to `target/failsafe-reports/`.

To run the JAR outside Compose, configure reachable PostgreSQL and Redis instances and then run `java -jar target/tomato-live-0.1.0-SNAPSHOT.jar`. The PostgreSQL database must already exist and the startup role needs permission to create the `tomato` schema on a fresh database and manage its objects.

| Environment variable | Default or purpose |
| --- | --- |
| `PORT` | HTTP port, defaults to `8080` |
| `SPRING_DATASOURCE_URL` | Defaults to `jdbc:postgresql://127.0.0.1:5432/tomato` |
| `SPRING_DATASOURCE_USERNAME` | Defaults to `tomato` |
| `SPRING_DATASOURCE_PASSWORD` | PostgreSQL password supplied by the environment |
| `SPRING_DATA_REDIS_HOST` | Defaults to `127.0.0.1` |
| `SPRING_DATA_REDIS_PORT` | Defaults to `6379` |
| `SPRING_DATA_REDIS_USERNAME`, `SPRING_DATA_REDIS_PASSWORD` | Redis ACL credentials when required |
| `SPRING_DATA_REDIS_SSL_ENABLED` | Set to `true` for Redis endpoints that require TLS |
| `TOMATO_EVAL_ENABLED` | Defaults to `false`. Set to `true` to enable `POST /api/eval/actors`. |
| `TOMATO_DEMO_ENABLED` | Defaults to `false`. Enables scoped routes and the independent `tomato_demo` migrations. |
| `TOMATO_DEMO_ADMISSION_ENABLED` | Defaults to `false`. Enables invitation-based admission when scoped routes are enabled. |
| `TOMATO_DEMO_SIMULATOR_ENABLED` | Defaults to `false`. Enables the restricted Simulator API and workload execution when scoped routes are enabled. |
| `TOMATO_DEMO_ADMISSION_CODE` | Private evaluator invitation of 32–256 characters. |
| `TOMATO_DEMO_JWT_SECRET_BASE64`, `TOMATO_DEMO_PAYMENT_SECRET` | Separate server-side demo JWT key and simulated-payment signing secret. Supply them through private runtime configuration. |
| `TOMATO_DEMO_SESSION_SECONDS`, `TOMATO_DEMO_MAX_ACTIVE_SESSIONS`, `TOMATO_DEMO_MAX_RETAINED_SESSIONS` | Session lifetime and admission limits. Defaults are 3,600 seconds, 12 active sessions and 128 retained sessions. |
| `TOMATO_AUTH_JWT_SECRET_BASE64` | Base64-encoded signing key of at least 32 random bytes. Required for issuing and accepting JWTs. |
| `TOMATO_PAYMENT_WEBHOOK_SECRET` | Exact provider signing key. A blank key disables webhook processing. |
| `TOMATO_PAYMENT_WEBHOOK_TOLERANCE_SECONDS` | Allowed past and future signature age, defaults to 300 seconds. |
| `TOMATO_RIDER_HEARTBEAT_TIMEOUT_SECONDS` | Seconds without a successful location ping before a rider goes offline. Defaults to 60. |
| `TOMATO_DISPATCH_RADIUS_METERS` | Pickup search radius. Defaults to 3000. |
| `TOMATO_DISPATCH_OFFER_SECONDS` | Deadline for accepting a new offer. Defaults to 30. |
| `TOMATO_DISPATCH_RETRY_MILLIS` | Delay before retrying a job without an eligible rider. Defaults to 1000. |
| `TOMATO_DISPATCH_POLL_MILLIS` | Background queue and recovery poll delay. Defaults to 250. |
| `TOMATO_DISPATCH_BATCH_SIZE` | Maximum jobs submitted per worker cycle. Defaults to 32. |
| `TOMATO_TRACKING_ETA_SPEED_KMH` | Average speed for geographical ETA. Defaults to 20. Accepts 0.1–150. |
| `TOMATO_TRACKING_LAST_KNOWN_RETENTION_SECONDS` | Expiration for the last recorded rider point, measured from the ping. Defaults to 86,400 seconds. Must be at least the heartbeat timeout and at most 604,800 seconds. |
| `TOMATO_TRACKING_POLL_MILLIS` | Delay between tracking refreshes. Defaults to 1000. Accepts 50–5000. |
| `TOMATO_TRACKING_KEEPALIVE_SECONDS` | Idle stream keepalive interval. Defaults to 10. Accepts 1–60. |
| `TOMATO_TRACKING_LIFETIME_SECONDS` | Maximum stream lifetime, further limited by JWT expiry. Defaults to 300. Accepts 1–3600. |
| `TOMATO_TRACKING_MAX_CONNECTIONS` | Maximum simultaneous tracking streams per app instance. Defaults to 512. Accepts 1–4096. |
| `TOMATO_SUPPORT_AI_ENABLED` | Enables optional model inference. Defaults to `false`. Support uses the grounded fallback by default. |
| `TOMATO_SUPPORT_AI_BASE_URL` | OpenAI-compatible base URL ending in the provider's API prefix, such as `https://api.openai.com/v1`. Blank by default. |
| `TOMATO_SUPPORT_AI_API_KEY`, `TOMATO_SUPPORT_AI_MODEL` | Server-side provider key and a model that supports Chat Completions function tools. Both are blank by default. |
| `TOMATO_SUPPORT_AI_TIMEOUT_SECONDS` | Overall time budget for the model flow, defaults to 15. Accepts 1–30. |
| `TOMATO_SUPPORT_AI_MAX_TOOL_ROUNDS` | Maximum rounds of model tool calls, defaults to 3. Accepts 1–5. |
| `TOMATO_SUPPORT_AI_MAX_CONCURRENT` | Maximum simultaneous model flows per instance, defaults to 8. Accepts 1–32. |

Compose reads `.env` and supplies its development password to the containers. A directly launched JVM reads environment variables from its own process environment. Keep deployment credentials in the deployment secret store.

## Persistence and deployment

Flyway owns schema changes. Append new versioned migrations under `src/main/resources/db/migration/` and keep applied migrations immutable. Flyway creates the `tomato` schema on a fresh database and records applied versions in `tomato.flyway_schema_history`. Hibernate targets the same schema with `ddl-auto=validate`. PostgreSQL owns durable business state. Redis stores current rider positions in a GEO index and tracks heartbeat times in a sorted set.

The Dockerfile builds a Linux image with a Java 21 runtime and a non-root application user. For AWS, the intended path is ECR for the image, ECS Fargate behind an HTTPS ALB, RDS for PostgreSQL, and a compatible ElastiCache endpoint. Keep database and cache endpoints private, configure TLS trust for the managed endpoints, and inject credentials from Secrets Manager. Use `/actuator/health/readiness` for ALB target checks. Before rolling out new migrations, agree on startup migration permissions and schema compatibility across application versions. [RDS PostgreSQL TLS](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/ssl-certificate-rotation-postgresql.html) · [ElastiCache TLS](https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/in-transit-encryption.html) · [ECS secret injection](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/secrets-envvar-secrets-manager.html)

## Test authentication and actor provisioning

The evaluator hook is disabled by default. Enable it with a signing key to provision test customers, restaurants, and riders. Use the private `issue-admin` command to provision an admin. The [Postman guide](docs/phase-2-postman.md) has startup commands, example requests, and expected responses.

## Test the order API

Use the Phase 3 guide for order creation and idempotency. On the current build, the owning restaurant needs a verified payment before it can accept an order. The Phase 4 guide covers the signed webhook and associated order checks. [Order creation guide](docs/phase-3-postman.md) · [Payment and order acceptance guide](docs/phase-4-postman.md)

## Test rider locations

Riders send authenticated updates to `POST /api/riders/{id}/location`. Each successful ping replaces their Redis GEO location and refreshes their heartbeat. [Manual rider location guide](docs/phase-5-postman.md)

## Test dispatch

READY orders enter a durable PostgreSQL work queue. Dispatch picks up Redis signals in the background, offers the order to an online rider with capacity, and records acceptance atomically. [Manual dispatch qualification](docs/phase-6-postman.md)

## Track an order

`GET /api/orders/{id}/track` requires the owning customer's JWT and returns `text/event-stream`. Open it with a Bearer header. Keep the shell variable private.

```powershell
curl.exe -N -H "Accept: text/event-stream" -H "Authorization: Bearer $customerToken" "http://127.0.0.1:8080/api/orders/$orderId/track"
```

Each `tracking` event contains a complete snapshot. The first event gives the current state, then the server sends another when a field changes.

```text
event: tracking
data: {"order_id":"4d341161-0561-42b8-89dd-7e0c8126ebbb","status":"PICKED_UP","rider_id":"361bfa24-0f99-4f66-88b0-1fada6dfa5e6","rider_location":{"lat":28.4744,"lng":77.504},"rider_location_updated_at":"2026-12-24T09:31:00.123Z","rider_online":false,"eta_seconds":null}

```

| Field | Meaning |
| --- | --- |
| `order_id`, `status` | Order UUID and current lifecycle status. Both are always present. |
| `rider_id` | Assigned rider's UUID once the rider accepts the offer. Null before assignment, including while an offer is pending. |
| `rider_location` | Latest available `{lat, lng}` while the assignment is active. An offline rider can still have a retained location. Null when the point is unavailable or tracking has ended. |
| `rider_location_updated_at` | UTC time the server recorded the point, in ISO 8601 format. Null when the location is null. |
| `rider_online` | True for fresh presence, false for a confirmed offline rider, null when presence is unknown or live tracking does not apply. |
| `eta_seconds` | Nonnegative geographical travel estimate in whole seconds. Zero on delivery and null when unavailable or cancelled. |

READY ETA includes rider to restaurant and restaurant to destination. After pickup it includes rider to destination only. The estimate uses straight-line distance and average speed and requires a fresh point. When the heartbeat expires, tracking keeps the retained location and its original timestamp and clears the ETA. Redis communication failure makes presence, location, timestamp and ETA null. Order status and the accepted rider ID remain available. When Redis responds again, the API uses the data still present there. A fresh rider ping restores live tracking after data loss.

Terminal `DELIVERED` and `CANCELLED` events suppress rider location and its timestamp and close the stream. Other closures can be retried with backoff and a valid token for a fresh snapshot. Polling can coalesce rapid changes and there is no historical replay. For a browser client, use `fetch` with `Authorization: Bearer …` and an SSE parser that reads the streaming response body. The native `EventSource` constructor has no option for custom request headers. [EventSource constructor](https://developer.mozilla.org/en-US/docs/Web/API/EventSource/EventSource) · [Tracking setup](docs/phase-7-postman.md) · [Tracking resilience checks](docs/phase-7.1-postman.md)

## Ask about an order

Send `POST /api/support/ask` with the owning customer's Bearer token and `Content-Type: application/json`. The question must contain 1–500 characters and include non-whitespace text.

```json
{"order_id":"4d341161-0561-42b8-89dd-7e0c8126ebbb","question":"Where is my order and why is it late?"}
```

The response includes `answer`, `order_status`, `fulfilment_stage`, `delay_reason`, `lateness`, verified payment and dispatch state, `evidence_at`, tracking `evidence`, `tools_used` and `response_mode`. The stage describes fulfilment. A non-null delay reason describes an observed issue such as an expired offer or stale tracking. The app has no promised delivery deadline, so `lateness` is `NO_PROMISED_DEADLINE`.

Tracking evidence includes rider assignment, tri-state presence, location freshness, its UTC timestamp and an optional straight-line ETA. Read-only backend tools establish the evidence even when the model is disabled or unavailable. The response says `FALLBACK` in that case and `AI` after a validated model tool-calling exchange. Live model use requires an API key for the configured provider. The provider receives the customer question and minimized tool results. [Support contract and qualification](docs/phase-8-report.md) · [Postman and provider setup](docs/phase-8-postman.md)

For Gemini, use `https://generativelanguage.googleapis.com/v1beta/openai/` as the API base. `gemini-3.5-flash-lite` is a candidate found during manual account qualification. The adapter replays optional Gemini thought signatures on their original tool calls. AI stays disabled by default. [Google OpenAI compatibility documentation](https://ai.google.dev/gemini-api/docs/openai) · [Gemini manual requalification](docs/phase-8-postman.md#6-repeat-live-qualification-in-the-existing-phase-8-project)

## Run the workload simulator

The Python 3.11+ simulator drives the public API through order placement, verified payment, restaurant preparation, dispatch, pickup, delivery and live tracking. Start with the smoke workload. Each wrapper run creates a fresh loopback Compose project and writes JSON and Markdown under `target/phase9/`. [PowerShell execution guide](docs/phase-9-guide.md) · [Phase 9 qualification](docs/phase-9-report.md)

```powershell
powershell.exe -NoProfile -File tools/load/run-phase9.ps1 -Profile smoke
```

## Run the integrated demo

The browser opens in **Scoped demo** mode. An invitation opens an isolated, restricted Admin session. The evaluator can provision actors, simulate a payment, dispatch a rider, complete delivery and inspect live tracking and order support from the four workspaces. Simulated payments are test transactions. The Windows launcher starts a disposable loopback Compose project with external AI disabled.

~~~powershell
Push-Location frontend
npm.cmd ci
Pop-Location
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\frontend\scripts\demo-stack.ps1
~~~

Open the loopback frontend URL printed by the launcher. The [demo guide](docs/phase-10-guide.md) covers private invitation handoff, the browser walkthrough, legacy operation and same-origin hosting. The [Phase 10.2B report](docs/phase-10.2b-report.md) records qualification and rollback evidence.

Add `-Simulator` to the disposable launcher to try the scoped Simulator workspace. Its run sizes, cleanup checks and reproduction commands are in the [Phase 10.2C report](docs/phase-10.2c-report.md).

See the implementation and verification reports. [Phase 1](docs/phase-1-report.md) · [Phase 2](docs/phase-2-report.md) · [Phase 3](docs/phase-3-report.md) · [Phase 4](docs/phase-4-report.md) · [Phase 5](docs/phase-5-report.md) · [Phase 6](docs/phase-6-report.md) · [Phase 7](docs/phase-7-report.md) · [Phase 7.1](docs/phase-7.1-report.md) · [Phase 8](docs/phase-8-report.md) · [Phase 9](docs/phase-9-report.md)

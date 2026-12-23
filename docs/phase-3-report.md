# Tomato Live Phase 3 report

## Summary and baseline

Three authenticated endpoints now create, read, and update orders in PostgreSQL. V3 adds the order table, exact money and coordinate columns, actor references, and customer-scoped idempotency. Phase 3 uses the existing resource-server filter, Spring Data JPA, Flyway, and shared error response. The supplied hackathon brief defines the routes, `Idempotency-Key`, the response's `id`, `status`, and `total`, and the principal lifecycle. It leaves the creation and status request field names, cancellation cutoffs, and replay status codes to the implementation.

The initial working tree was on `main` at `810bb71`, tracking `origin/main`. The index was empty. The following changes were already present.

- The modified tracked files were `.env.example`, `README.md`, `compose.yaml`, `pom.xml`, `src/main/java/com/tomato/live/TomatoLiveApplication.java`, `src/main/resources/application.yml`, and `src/test/java/com/tomato/live/InfrastructureIT.java`.
- The untracked Phase 2 work comprised both `docs/phase-2-*.md` files, the `actor`, `auth`, and `web` source packages, `V2__create_actors.sql`, `Phase2IT.java`, and `auth/JwtTokensTest.java` under the test source tree.
- An ignored local `.env` was present. The Phase 3 verification uses isolated infrastructure and keeps the local environment file and Compose database intact.

The Phase 2 documentation correction is in `docs/phase-2-postman.md`. Key generation uses `RandomNumberGenerator.Create()`, its instance `GetBytes()`, and `Dispose()` in a `finally` block for Windows PowerShell 5.1.

## Database and transaction design

`V3__create_orders.sql` adds `tomato.orders`. `id` is a UUID primary key. `customer_id` and `restaurant_id` reference existing actors. The service checks the persisted actor roles before creation. The actor model has no role-update flow in this phase. Hibernate validates the mapped table, and the migration manages all DDL.

| Columns or index | Purpose |
| --- | --- |
| `total numeric(12,2)` | Positive decimal amount through 9999999999.99 |
| `delivery_lat numeric(10,8)`, `delivery_lng numeric(11,8)` | Exact accepted coordinate values, checked against latitude and longitude bounds |
| `status varchar(16)` | Database check restricts values to the six lifecycle states |
| `created_at`, `updated_at` | PostgreSQL timestamps with time zone. A repeated update leaves `updated_at` intact. |
| Unique `(customer_id, idempotency_key)` | Enforces the idempotency invariant and indexes customer lookups |
| `orders_restaurant_idx` | Indexes the restaurant foreign key |
| `idempotency_key varchar(128)` | Stores the validated key on the order row |

**Creation** runs in a single `READ COMMITTED` transaction. A replay can use the existing committed row immediately. For a new key, PostgreSQL `INSERT ... ON CONFLICT DO NOTHING` arbitrates competing inserts. The follow-up SELECT gets a fresh snapshot and can read the winner's committed row. Key and order occupy the same row, so rollback releases the key. There is no expiry window in Phase 3. [PostgreSQL INSERT](https://www.postgresql.org/docs/17/sql-insert.html) · [PostgreSQL transaction isolation](https://www.postgresql.org/docs/17/transaction-iso.html)

**Lifecycle updates** take a JPA pessimistic write lock on the order, then check ownership and the current state inside that transaction. PostgreSQL serializes requests for that row. The later request observes the winning status before deciding. This is also the point where a later phase can check payment or assignment under the same transaction. [Spring Data JPA locking](https://docs.spring.io/spring-data/jpa/reference/jpa/locking.html)

## API contract

Every order request uses a bearer JWT. The caller ID and role come from its validated claims.

| Method and path | Body | Success |
| --- | --- | --- |
| POST `/api/orders` | `{"restaurant_id":"<uuid>","total":249.50,"delivery_lat":28.4744,"delivery_lng":77.504}` plus `Idempotency-Key` | 201 with `Location` for a new order. 200 with the same ID and current order for an equivalent replay. |
| GET `/api/orders/{id}` | None | 200 with the order |
| POST `/api/orders/{id}/status` | `{"status":"ACCEPTED"}` | 200 with the current representation after update or a permitted repeat |

Responses contain `id`, `status`, `total`, `customer_id`, `restaurant_id`, `delivery_lat`, `delivery_lng`, `created_at`, and `updated_at`. The total is a JSON number. IDs are UUID strings.

```json
{
  "id": "<order-uuid>",
  "status": "PLACED",
  "total": 249.50,
  "customer_id": "<customer-uuid>",
  "restaurant_id": "<restaurant-uuid>",
  "delivery_lat": 28.4744,
  "delivery_lng": 77.504,
  "created_at": "<timestamp>",
  "updated_at": "<timestamp>"
}
```

The key is case-sensitive, per customer, and between 1 and 128 ASCII letters, digits, or characters from `._~-`. Exactly one header is required. The service compares the original restaurant, total, and delivery coordinates directly. Decimal comparison uses numeric equality after validation, so `249.5` and `249.50` are equivalent. Changed details produce HTTP 409 `IDEMPOTENCY_CONFLICT`. The existing API error shape carries 400 for invalid input, 401 for missing or invalid credentials, 403 for role or ownership failures, 404 for unknown order IDs, and 409 for lifecycle or key conflicts.

## Authorization and lifecycle

| Role | Create | Read | Request status |
| --- | --- | --- | --- |
| Customer | Own orders | Own orders | Cancel own `PLACED` order |
| Restaurant | 403 | Orders for that restaurant | Accept, ready or cancel its own orders within the lifecycle |
| Rider | 403 | 403 | 403 pending assignment ownership |
| Admin | 403 | Any order | 403 |

| Current state | Allowed next state | Phase 3 public access |
| --- | --- | --- |
| PLACED | ACCEPTED | Owning restaurant |
| PLACED | CANCELLED | Owning customer or restaurant |
| ACCEPTED | READY or CANCELLED | Owning restaurant |
| READY | PICKED_UP | Reserved for the assigned rider workflow |
| PICKED_UP | DELIVERED | Reserved for the assigned rider workflow |
| CANCELLED or DELIVERED | Terminal | No outgoing transitions |

A caller authorized for the target status who owns the order can repeat an already-reached status and receive HTTP 200 without a write. A stale request for a different target must pass the same state checks as any other update. Payment gating belongs in Phase 4 at `PLACED → ACCEPTED`. In Phase 3, the owning restaurant can accept without payment processing. When assignment arrives, the pickup and delivery actions will need assigned-rider authorization. Phase 3 introduces neither fake payment state nor placeholder assignments.

## Files changed

| File | Change |
| --- | --- |
| `src/main/resources/db/migration/V3__create_orders.sql` | Adds order persistence, constraints, and indexes |
| `src/main/java/com/tomato/live/order/CustomerOrder.java`, `OrderStatus.java`, `OrderRepository.java` | Entity, lifecycle graph and exact status-name parsing, and PostgreSQL writes and locking |
| `src/main/java/com/tomato/live/order/OrderService.java` | Transactions, ownership, transition checks, and idempotency |
| `src/main/java/com/tomato/live/order/OrderController.java`, `CreateOrderRequest.java`, `UpdateOrderStatusRequest.java`, `OrderResponse.java` | Authenticated HTTP contract, validation, and OpenAPI |
| `src/main/java/com/tomato/live/auth/AuthenticatedActor.java` | Typed identity and role from the verified principal |
| `src/main/java/com/tomato/live/web/ApiException.java`, `ApiExceptionHandler.java` | Structured domain errors and snake_case validation field names |
| `src/test/java/com/tomato/live/order/OrderIT.java`, `OrderStatusTest.java` | Order integration and lifecycle graph tests |
| `src/test/java/com/tomato/live/testing/LocalContainers.java`, `InfrastructureIT.java`, `Phase2IT.java` | Test database and cache bindings to host loopback, plus V3 in the existing migration assertion |
| `README.md`, `docs/phase-3-postman.md`, `docs/phase-3-report.md` | Setup, manual verification, and design evidence |
| `docs/phase-2-postman.md` | Separate PowerShell 5.1 correction |

## Verification

Final verification on 23 December 2026 used Temurin 21.0.12.1, Docker Desktop's `desktop-linux` engine, PostgreSQL 17.12, and Redis Testcontainers. Maven reported `BUILD SUCCESS` with **34 tests passed** across Surefire and Failsafe.

```powershell
$env:JAVA_HOME = 'C:\Users\Oggy\.jdks\temurin-21.0.12.1'
$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine'
.\mvnw.cmd -o -B -ntp verify
docker --context desktop-linux compose --env-file .env.example config --quiet
docker --context desktop-linux compose --project-name tomato-phase3-verify-c7f2960a --env-file .env.example build app
git diff --check
```

| Check | Observed result |
| --- | --- |
| Unit tests | 4 passed. The order test checked all 36 pairs of lifecycle states, including the deferred rider transitions and terminal states. |
| Infrastructure and Phase 2 | 6 infrastructure tests and 13 actor and JWT integration tests passed. The application initialized from a clean database, with V1 through V3 applied and JPA schema validation, Redis, readiness, and Swagger UI working. |
| Phase 2 upgrade | `OrderIT` applied V1 and V2 first, inserted an actor, then booted Phase 3 against that database. Flyway applied just V3. SQL verified all three successful migration versions and the preserved actor. |
| Phase 3 HTTP and validation | All 11 `OrderIT` cases passed. The suite exercised stored decimal values and ownership, bad JWTs, invalid IDs and body fields, malformed, missing and repeated keys, supported and forbidden transitions, and OpenAPI metadata. The first run showed Jackson accepted numeric enum ordinals. Exact status-name parsing fixed it, and the final run verified rejection of both `1` and `"1"`. |
| Concurrent equivalent creation | A test transaction held a table lock. `pg_stat_activity` confirmed both HTTP inserts were waiting before release. The requests returned 201 and 200 with the same ID, and SQL found exactly one row for the customer and key. |
| Concurrent accept and cancel | A test transaction held a row lock on a placed order. `pg_stat_activity` confirmed both HTTP updates reached PostgreSQL and waited. One returned 200, one returned 409, and the stored status matched the successful request. |
| Rollback and restart | A simulated failure after insertion left zero rows for the key. The next request created one order. Closing and starting a new application instance against the same database preserved the order and key, and the equivalent replay returned HTTP 200 with the same ID. Flyway reported that no migration was necessary on the restarted instances. |
| Compose and packaged build | Compose configuration validation passed and the final application image built successfully in the isolated verification project. The test application instances started separately against temporary Docker services, with PostgreSQL and Redis ports observed on `127.0.0.1`. The development Compose stack was outside those runs. |
| PowerShell and Postman guide | Windows PowerShell 5.1 generated 32 random key bytes with the revised Phase 2 code. The documented order outcomes were exercised by HTTP integration tests. The Postman UI itself was not used for verification. |

The final run reported zero failures, errors, or skips. [Order integration test results](../target/failsafe-reports/com.tomato.live.order.OrderIT.txt) · [Lifecycle unit test results](../target/surefire-reports/com.tomato.live.order.OrderStatusTest.txt) · [Infrastructure results](../target/failsafe-reports/com.tomato.live.InfrastructureIT.txt) · [Phase 2 integration results](../target/failsafe-reports/com.tomato.live.Phase2IT.txt)

## Commit boundaries for manual review

1. Review and commit the pre-existing Phase 2 work against `810bb71`. Several files contain Phase 3 edits on top of that baseline. Review their Phase 2 portions separately.
2. Commit the Phase 2 PowerShell 5.1 correction as a small documentation change.
3. Commit the Phase 3 order feature, shared error and principal changes, V3, updated tests, and documentation together. The Phase 3 tests depend on the new schema and contract.

## Known limits

Phase 3 receives the order total as an exact decimal from the caller. Menu pricing and payment confirmation are outside the implemented order contract. Idempotency maps a key to its order for as long as that row is retained. The official external evaluator and live deployment remain unverified. See the [manual Postman guide](phase-3-postman.md) for the order flow.

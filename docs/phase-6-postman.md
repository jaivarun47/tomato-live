# Phase 6 Postman guide

## Start the local app and create test actors

Use the same Compose project, database credentials, JWT key and webhook secret as the local stack. Enable the evaluator in the launching shell. The command assumes PostgreSQL and Redis are already running. For a new stack, first start the dependencies using the earlier guides. Use an isolated project for reproducible capacity tests if other riders are actively pinging the existing stack. [Actor setup](phase-2-postman.md#start-the-application) · [Payment setup and signer](phase-4-postman.md)

```powershell
$env:TOMATO_EVAL_ENABLED = 'true'
docker --context desktop-linux compose up --build --detach --wait --no-deps app
```

Set a private Postman `baseUrl` to `http://localhost:8080` or the local port. **GET** `{{baseUrl}}/actuator/health/readiness` with **No Auth** should return **200** and `{"status":"UP"}`. Swagger UI is available at `/docs`.

**POST** `{{baseUrl}}/api/eval/actors` with **No Auth**, `Content-Type: application/json`, and this body.

```json
{"riders":2,"restaurants":1,"customers":1,"near":{"lat":28.4744,"lng":77.504},"rider_capacity":1}
```

Expect **200**. Store IDs and bearer tokens privately as `riderId`, `riderToken`, `otherRiderId`, `otherRiderToken`, `restaurantId`, `restaurantToken`, and `customerToken`. Only the first rider needs to ping during the initial capacity test.

**POST** `/api/riders/{{riderId}}/location` with `riderToken` and raw JSON `{"lat":28.4744,"lng":77.504}`. Expect **204**. Send a fresh ping every few seconds while testing to keep the rider online.

## Dispatch a paid order

1. **POST** `/api/orders` as the customer, with `Content-Type: application/json` and a new `Idempotency-Key`. Use `{"restaurant_id":"{{restaurantId}}","total":249.50,"delivery_lat":28.50,"delivery_lng":77.52}`. Save the **201** response ID as `orderId`.
2. Sign a `payment.succeeded` event with the new order ID and amount `249.50`. Send **POST** `/api/payments/webhook` with **No Auth**, the exact generated binary body file, `Content-Type: application/json` and its `X-Signature` header. Expect **200**. [PowerShell 5.1 signature procedure](phase-4-postman.md#generate-a-signed-webhook-with-windows-powershell-51)
3. **POST** `/api/orders/{{orderId}}/status` as the restaurant with `{"status":"ACCEPTED"}`, then `{"status":"READY"}`. Both return **200**. READY makes the order eligible for the background worker.
4. **GET** `/api/riders/{{riderId}}/offers` with `riderToken` and no body. Poll until the response contains your order, then save the offer UUID as `offerId`. An empty queue returns **200** with `{"offers":[]}`. Each offer has only `offer_id` and `order_id`.
5. **POST** `/api/riders/{{riderId}}/offers/{{offerId}}/accept` with `riderToken` and **no request body**. Expect **200** with `{"offer_id":"<offer UUID>","order_id":"<order UUID>","rider_id":"<rider UUID>"}`. The same request returns the same assignment on retry.
6. **GET** `/api/orders/{{orderId}}` with `riderToken`. Expect **200**, `status` still `READY`, and `rider_id` matching `riderId`.

## Verify capacity and delivery

With the first assignment active and the second rider still offline, repeat steps 1–3 for a second order. The capacity-one rider's offer list remains empty. Use the first order ID for the following two status requests:

- **POST** `/api/orders/{{orderId}}/status` with `riderToken` and `{"status":"PICKED_UP"}`. Expect **200** and `PICKED_UP`.
- Send `{"status":"DELIVERED"}` to the same URL as the same rider. Expect **200** and `DELIVERED`. A repeat returns **200** with the same order. The next offer for the second order should appear as the worker retries.
- Accept and complete the second order in the same way to free the slot for the next test.

## Verify expiration and permissions

Ping both riders just before this test. Put the first at `28.4744,77.504` and the second at `28.478,77.504`. Create and ready a third paid order. The first rider should receive an offer. Save its ID, leave it unaccepted and wait past the default 30-second deadline.

| Test | Request | Expected |
| --- | --- | --- |
| Late accept | POST the saved offer's accept URL with the first rider's token and no body | **409 `OFFER_EXPIRED`** |
| Expired list | GET the first rider's offers as the first rider | The expired UUID is absent |
| Reoffer | GET the second rider's offers with the second rider's token | A fresh offer UUID for the same order |
| Cross-rider list | GET the second rider's offers with the first rider's token | **403 `FORBIDDEN`** |
| Cross-rider accept | POST the second rider's offer accept URL with the first rider's token | **403 `FORBIDDEN`** |
| Owner mismatch at offer level | POST `/api/riders/{{riderId}}/offers/<second-rider-offer-uuid>/accept` with the first rider's token | **403 `FORBIDDEN`** |
| Missing JWT | GET either offers URL with **No Auth** | **401 `UNAUTHORIZED`** |
| Unassigned pickup | POST the third order's status with the first rider's token and `{"status":"PICKED_UP"}` | **403 `FORBIDDEN`** |

For all status POSTs use `Content-Type: application/json`. Use no request body for offer GET or accept.

## Read-only inspection

Substitute a real UUID and keep the same Compose context and project. Redis's queue is transient and can be empty even when work is waiting in PostgreSQL.

```powershell
$orderId = '<order-uuid>'
$riderId = '<rider-uuid>'
docker --context desktop-linux compose exec -T postgres psql -X -U tomato -d tomato -c "SELECT order_id, rider_id, status, created_at, expires_at, accepted_at, resolved_at FROM tomato.dispatch_offers WHERE order_id = '$orderId' ORDER BY created_at;"
docker --context desktop-linux compose exec -T postgres psql -X -U tomato -d tomato -c "SELECT order_id, ready_at, due_at, retry_round FROM tomato.dispatch_jobs WHERE order_id = '$orderId';"
docker --context desktop-linux compose exec -T redis redis-cli ZRANGE tomato:dispatch:ready 0 19 WITHSCORES
docker --context desktop-linux compose exec -T redis redis-cli ZSCORE 'tomato:rider:{locations}:heartbeat' $riderId
```

After delivery, the last offer row is `COMPLETED` and the job query is empty. An expired offer remains as an `EXPIRED` audit row while the work continues for its order.

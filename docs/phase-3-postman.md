# Phase 3 Postman guide

This guide records the Phase 3 checkpoint. The current build requires a verified payment before the restaurant acceptance step. [Phase 4 Postman guide](phase-4-postman.md)

## Start or reuse the local stack

Use the Phase 2 startup instructions to enable the evaluation hook and supply a local signing key. Reuse your current signing key if you want existing tokens to keep working. Reuse the existing `.env` and database credentials if you already have a local stack. From the repository root, run `docker compose up --build --detach --wait` with the working Docker context. Flyway applies V3 during startup. Leave the PostgreSQL volume in place. [Phase 2 startup instructions](phase-2-postman.md#start-the-application)

Set a private Postman environment variable `baseUrl` to `http://localhost:8080` or the configured `TOMATO_PORT`. Check `GET {{baseUrl}}/actuator/health/readiness` for HTTP 200 and `{"status":"UP"}`. Open `{{baseUrl}}/docs` to see the order operations.

## Provision test actors

Send **POST** `{{baseUrl}}/api/eval/actors` with **No Auth** and a raw JSON body.

```json
{
  "riders": 1,
  "restaurants": 2,
  "customers": 2,
  "near": {"lat": 28.4744, "lng": 77.504},
  "rider_capacity": 2
}
```

Expect HTTP 200. Privately save the first customer's token as `customerToken`, the second as `otherCustomerToken`, and the first restaurant's ID and token as `restaurantId` and `restaurantToken`. Save the second restaurant's token as `otherRestaurantToken`. Enter these variables in Postman's **Bearer Token** field when the table calls for them.

## Create and retrieve an order

Send **POST** `{{baseUrl}}/api/orders` with `{{customerToken}}` and the header `Idempotency-Key: phase3-walkthrough-001`. Use a new key when you start a new walkthrough.

```json
{
  "restaurant_id": "{{restaurantId}}",
  "total": 249.50,
  "delivery_lat": 28.4744,
  "delivery_lng": 77.504
}
```

Expect HTTP 201 and a `Location: /api/orders/<order-id>` response header. Save the returned ID as `orderId`. An example response follows.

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

Send **GET** `{{baseUrl}}/api/orders/{{orderId}}` using `{{customerToken}}`. Expect HTTP 200 and that order.

## Replay and test the lifecycle

Run these requests in order using the IDs and key from above.

| Action | Actor and request | Expected result |
| --- | --- | --- |
| Replay creation | Send the original POST with `customerToken`, the same body and the same key | HTTP 200, the same order ID and current status |
| Reuse the key with a different total | Send the same POST with `total` changed to `250.50` | HTTP 409, `IDEMPOTENCY_CONFLICT` |
| Try to skip acceptance | POST `/api/orders/{{orderId}}/status` as `restaurantToken` with `{"status":"READY"}` | HTTP 409, `INVALID_ORDER_TRANSITION` |
| Accept | POST to the same status endpoint with `restaurantToken` and `{"status":"ACCEPTED"}` | HTTP 200, order status `ACCEPTED` |
| Repeat acceptance | Send the same status request again | HTTP 200, same status and `updated_at` |
| Attempt cancellation after acceptance | POST `{"status":"CANCELLED"}` with `customerToken` | HTTP 409, `INVALID_ORDER_TRANSITION` |
| Mark ready | POST `{"status":"READY"}` with `restaurantToken` | HTTP 200, order status `READY` |
| Try another customer's token | GET `/api/orders/{{orderId}}` with `otherCustomerToken` | HTTP 403, `FORBIDDEN` |
| Try another restaurant's token | POST a status change with `otherRestaurantToken` | HTTP 403, `FORBIDDEN` |
| Try without credentials | GET `/api/orders/{{orderId}}` with **No Auth** | HTTP 401, `UNAUTHORIZED` |
| Omit the idempotency key | POST a valid order with `customerToken` and no `Idempotency-Key` | HTTP 400, `INVALID_IDEMPOTENCY_KEY` |

To see a successful cancellation, create a second order with a fresh key and send `{"status":"CANCELLED"}` as its customer while it is `PLACED`. Expect HTTP 200. The restaurant's later attempt to accept it returns HTTP 409.

A status conflict uses the shared error format.

```json
{
  "status": 409,
  "code": "INVALID_ORDER_TRANSITION",
  "message": "Cannot change order status from PLACED to READY.",
  "path": "/api/orders/<order-uuid>/status",
  "violations": []
}
```

Phase 3 exposes the customer and restaurant actions above. Rider pickup and delivery require assignment in a later phase.

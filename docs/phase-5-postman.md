# Phase 5 Postman guide

## Start the app and provision actors

From the repository root, reuse the existing Compose project, JWT key, payment webhook settings, and database credentials. Enable the evaluator for this local run. The application rebuild is the only required service restart when PostgreSQL and Redis are already running. For a new project, start the dependencies with the Phase 2 guide first. [Phase 2 startup](phase-2-postman.md#start-the-application)

```powershell
$env:TOMATO_EVAL_ENABLED = 'true'
$env:TOMATO_RIDER_HEARTBEAT_TIMEOUT_SECONDS = '60'
docker --context desktop-linux compose up --build --detach --wait --no-deps app
```

Set a private Postman variable `baseUrl` to `http://localhost:8080` or the current port. Send **GET** `{{baseUrl}}/actuator/health/readiness` with **No Auth** and no body. Expect HTTP **200** and `{"status":"UP"}`. Open `{{baseUrl}}/docs` to see the rider endpoint.

Send **POST** `{{baseUrl}}/api/eval/actors` with **No Auth**, `Content-Type: application/json`, and this body.

```json
{"riders":2,"restaurants":0,"customers":1,"near":{"lat":28.4744,"lng":77.504},"rider_capacity":2}
```

Expect HTTP **200**. Privately save the first rider's `id` and `token` as `riderId` and `riderToken`. Save the other rider's ID as `otherRiderId` and the customer's token as `customerToken`. Each new rider starts offline until their first successful ping.

## Send a location update

Use **POST** `{{baseUrl}}/api/riders/{{riderId}}/location`, **Bearer Token** `{{riderToken}}`, and `Content-Type: application/json`. Set **Body → raw → JSON**.

```json
{"lat":28.4744,"lng":77.5040}
```

Expect HTTP **204** and an empty body. Keep the ID in the following local PowerShell variable for the read-only checks. Redis uses longitude first in `GEOPOS` results.

```powershell
$riderId = '<rider UUID copied from Postman>'
docker --context desktop-linux compose exec -T redis redis-cli GEOPOS 'tomato:rider:{locations}:geo' $riderId
docker --context desktop-linux compose exec -T redis redis-cli ZSCORE 'tomato:rider:{locations}:heartbeat' $riderId
docker --context desktop-linux compose exec -T redis redis-cli TIME
```

Before the first ping, both member lookups are empty. After a successful ping, `GEOPOS` returns approximate coordinates near `77.5040`, `28.4744`, and `ZSCORE` returns the server's heartbeat in Unix milliseconds. Redis `TIME` returns seconds and microseconds. Compare the score to `seconds × 1000 + floor(microseconds / 1000)` to find its age.

## Verify replacement and rejection

All rows use **POST** with `Content-Type: application/json`. Use `/api/riders/{{riderId}}/location` except where the table specifies another ID. Re-run the read-only Redis checks to confirm the last valid coordinates.

| Test | Authentication and JSON | Expected result |
| --- | --- | --- |
| Replace coordinates | `riderToken`, `{"lat":28.4750,"lng":77.5050}` | **204**. The same UUID resolves to the new coordinates with a refreshed heartbeat. |
| Missing or invalid token | **No Auth**, then **Bearer Token** `invalid-jwt`, with the valid body | **401 `UNAUTHORIZED`** for both requests. |
| Wrong role | `customerToken`, valid body | **403 `FORBIDDEN`**. |
| Cross-rider request | `riderToken`, valid body, change the URL ID to `otherRiderId` | **403 `FORBIDDEN`**. The other rider stays offline. |
| Missing coordinate | `riderToken`, `{"lat":28.475}` | **400 `VALIDATION_FAILED`**, with `lng` in the violations. |
| Outside Redis GEO bounds | `riderToken`, `{"lat":85.05112879,"lng":0}` | **400 `VALIDATION_FAILED`**. |
| Malformed coordinate | `riderToken`, `{"lat":"28.475","lng":77.505}` | **400 `MALFORMED_JSON`**. |

## Verify expiry and recovery

1. Send a valid ping and record the heartbeat score.
2. Stop sending pings for at least 60 seconds. At an age of 60,000 milliseconds, that rider is offline. The scheduled sweep normally removes both Redis members within the next few seconds on an idle local stack. Re-run the read-only checks after 66 seconds with the default configuration.
3. Send another valid **POST** with the rider token and coordinates. Expect **204** and a fresh score and GEO position.

Raw Redis GEO commands can show expired members briefly before the sweep. The application’s internal nearby query filters them by heartbeat at query time. Dispatch availability and capacity checks are later phases.

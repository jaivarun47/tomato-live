# Phase 2 Postman guide

## Start the application

Use PowerShell from the repository root with Docker Desktop's Linux engine running. Copy `.env.example` to `.env` for a new local setup. If you already have a local database volume, keep its current PostgreSQL credentials in `.env`.

Generate a temporary local signing key and enable the evaluator in the current shell.

```powershell
$tomatoKeyBytes = [byte[]]::new(32)
$tomatoRandom = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try {
    $tomatoRandom.GetBytes($tomatoKeyBytes)
} finally {
    $tomatoRandom.Dispose()
}
$env:TOMATO_AUTH_JWT_SECRET_BASE64 = [Convert]::ToBase64String($tomatoKeyBytes)
$env:TOMATO_EVAL_ENABLED = 'true'
docker compose up --build --detach --wait
```

On macOS or Linux, you can use `export TOMATO_AUTH_JWT_SECRET_BASE64="$(openssl rand -base64 32)"` and `export TOMATO_EVAL_ENABLED=true`. On Windows with multiple Docker contexts, use `docker --context desktop-linux compose` in the commands if that is your working engine.

Use `http://localhost:8080` as the Postman base URL, or the port configured by `TOMATO_PORT`. Check `GET /actuator/health/readiness` for HTTP 200 and `{"status":"UP"}`, then open `/docs`.

## Create evaluation actors

In Postman select **POST**, enter `http://localhost:8080/api/eval/actors`, and choose **No Auth**. Set **Body → raw → JSON**.

```json
{
  "riders": 2,
  "restaurants": 1,
  "customers": 1,
  "near": {"lat": 28.4744, "lng": 77.5040},
  "rider_capacity": 2
}
```

Expect HTTP 200 and the following structure. Every request creates fresh UUIDs and tokens. The values below are placeholders.

```json
{
  "riders": [
    {"id": "<rider-uuid-1>", "token": "<rider-jwt-1>", "capacity": 2},
    {"id": "<rider-uuid-2>", "token": "<rider-jwt-2>", "capacity": 2}
  ],
  "restaurants": [
    {"id": "<restaurant-uuid>", "token": "<restaurant-jwt>"}
  ],
  "customers": [
    {"id": "<customer-uuid>", "token": "<customer-jwt>"}
  ]
}
```

Counts are integers from 0 to 1,000 per role. Capacity is a positive integer. Latitude ranges from −90 to 90, and longitude from −180 to 180. Riders and restaurants receive coordinates within 0.00025 degrees per axis of `near`, clamped at the coordinate limits. Rider coordinates are initial data for the later location module.

## Negative requests and authentication

| Request | Expected result |
| --- | --- |
| POST with `riders: -1` or `riders: 1001` | HTTP 400, `VALIDATION_FAILED`, field `riders` |
| POST with `near.lat: 91` or `near.lng: -181` | HTTP 400, `VALIDATION_FAILED` |
| POST with `rider_capacity: 0` or the field omitted | HTTP 400, `VALIDATION_FAILED`, field `rider_capacity` |
| POST with a truncated body or a fractional rider count | HTTP 400, `MALFORMED_JSON` |
| GET `/api/eval/actors` with **No Auth** | HTTP 401, `UNAUTHORIZED` |
| GET to the same URL with **Bearer Token** and the literal value `not-a-jwt` | HTTP 401, `UNAUTHORIZED` |
| GET to the same URL with a valid issued token in **Bearer Token** | HTTP 405, `METHOD_NOT_ALLOWED`. Authentication succeeded and MVC rejected the method. |
| POST after disabling evaluation and recreating the app | HTTP 404, `NOT_FOUND` |

Errors share the same shape. Field violations are populated for request validation.

```json
{
  "status": 400,
  "code": "VALIDATION_FAILED",
  "message": "Request fields failed validation.",
  "path": "/api/eval/actors",
  "violations": [{"field": "rider_capacity", "message": "must be greater than 0"}]
}
```

The integration suite covers expiration, signature rejection, and role denial through controllers defined in test sources.

## Issue an admin credential

With the stack up and the same signing key in your environment, run this from a private operator shell. The command starts a one-off process, creates the admin in PostgreSQL, and prints one JSON line with its ID and bearer token. Keep that line private.

```powershell
docker compose run --rm --no-deps app issue-admin
```

To renew the token for an existing admin, append its UUID to the command. A directly launched JAR supports `java -jar target/tomato-live-0.1.0-SNAPSHOT.jar issue-admin [existing-admin-id]` with the database and key environment supplied.

To restore default local operation, set `$env:TOMATO_EVAL_ENABLED = 'false'` and run `docker compose up --detach --wait` again. Use `docker compose down` when finished to stop the services while retaining the PostgreSQL volume.

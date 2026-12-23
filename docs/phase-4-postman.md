# Phase 4 Postman guide

## Start the application safely

Use the same working directory, Compose project, PostgreSQL credentials, and JWT key as the existing development stack. In the shell that runs Compose, supply a local webhook secret through the environment. The example below uses a placeholder. Start dependencies first if the stack is new using the Phase 2 guide. [Phase 2 startup instructions](phase-2-postman.md#start-the-application)

```powershell
$env:TOMATO_PAYMENT_WEBHOOK_SECRET = '<local-webhook-secret>'
docker --context desktop-linux compose up --build --detach --wait --no-deps app
```

Run this manual rebuild when you are ready to restart the app container. The database and Redis containers can keep running. For a public evaluation deployment, set the organizer-supplied webhook secret in the deployment's secret configuration.

Set the private Postman variable `baseUrl` to `http://localhost:8080` or the current `TOMATO_PORT`. Send **GET** `{{baseUrl}}/actuator/health/readiness` with **No Auth**, no custom headers, and no body. Expect **200** and `{"status":"UP"}`. This confirms the app can reach PostgreSQL and Redis.

## Provision actors and create an unpaid order

Send **POST** `{{baseUrl}}/api/eval/actors` with **No Auth** and `Content-Type: application/json`. Use this raw JSON body.

```json
{"riders":0,"restaurants":2,"customers":1,"near":{"lat":28.4744,"lng":77.504},"rider_capacity":2}
```

Expect **200** with one customer and two restaurants. Store their credentials in a private Postman environment as `customerToken`, `restaurantToken`, `otherRestaurantToken`, and the first restaurant's ID as `restaurantId`. This supplies the real order owner and a second restaurant for the authorization check.

Send **POST** `{{baseUrl}}/api/orders` with **Bearer Token** `{{customerToken}}`, `Content-Type: application/json`, and a fresh `Idempotency-Key`, such as `phase4-order-001`. Use this raw JSON.

```json
{"restaurant_id":"{{restaurantId}}","total":249.50,"delivery_lat":28.4744,"delivery_lng":77.504}
```

Expect **201**, a new order ID, and `"status":"PLACED"`. Save the ID as `orderId`. Repeat with a different idempotency key to create a second unpaid order and save its ID as `secondOrderId`. The second order is for the amount mismatch test.

For status requests, send **POST** `{{baseUrl}}/api/orders/{{orderId}}/status` with a **Bearer Token**, `Content-Type: application/json`, and the JSON body specified below. Start with `{{restaurantToken}}` and `{"status":"ACCEPTED"}`. Expect **409 `ORDER_PAYMENT_REQUIRED`**. This verifies the owning restaurant cannot move an unpaid order out of `PLACED`.

## Generate a signed webhook with Windows PowerShell 5.1

Paste this function into the shell that holds your local secret. It writes a UTF-8 file without a BOM and signs the same bytes that it writes. Keep the generated headers private.

```powershell
function New-TomatoSignedPayment {
    param(
        [string]$EventId,
        [guid]$OrderId,
        [string]$Amount,
        [string]$SigningKey = $env:TOMATO_PAYMENT_WEBHOOK_SECRET
    )

    if ([string]::IsNullOrWhiteSpace($SigningKey)) { throw 'Set the local webhook secret first.' }

    $body = '{"id":"' + $EventId + '","type":"payment.succeeded","data":{"order_id":"' +
        $OrderId.ToString() + '","amount":' + $Amount + '}}'
    $bodyBytes = [Text.Encoding]::UTF8.GetBytes($body)
    $timestamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds().ToString([Globalization.CultureInfo]::InvariantCulture)
    $prefixBytes = [Text.Encoding]::UTF8.GetBytes($timestamp + '.')
    $messageBytes = [byte[]]($prefixBytes + $bodyBytes)

    $mac = [System.Security.Cryptography.HMACSHA256]::new([Text.Encoding]::UTF8.GetBytes($SigningKey))
    try {
        $hex = [BitConverter]::ToString($mac.ComputeHash($messageBytes)).Replace('-', '').ToLowerInvariant()
    } finally {
        $mac.Dispose()
    }

    $path = Join-Path $env:TEMP ('tomato-payment-' + [Guid]::NewGuid().ToString('N') + '.json')
    [IO.File]::WriteAllBytes($path, $bodyBytes)
    [pscustomobject]@{ Path = $path; Signature = ('t=' + $timestamp + ',v1=' + $hex) }
}

$orderId = '<order-uuid-from-postman>'
$secondOrderId = '<second-order-uuid-from-postman>'
$eventId = 'evt_' + [Guid]::NewGuid().ToString('N')
$verified = New-TomatoSignedPayment -EventId $eventId -OrderId $orderId -Amount '249.50'
$verified
```

In Postman create a **POST** request to `{{baseUrl}}/api/payments/webhook` with **No Auth**. Set `Content-Type: application/json` and `X-Signature` to the generated `Signature`. In **Body → binary**, select the generated `Path` file. Binary mode sends the file bytes directly. For subsequent rows, replace both the header and file as a pair. If a header expires, rerun the function with the same event fields and use the new pair.

| Test | Body file and header | Expected result and purpose |
| --- | --- | --- |
| Verify the payment | Use the `$verified` pair | **200**, `{"status":"verified"}`. A verified payment is recorded and the order stays `PLACED`. |
| Repeat the event | Resend the same pair within the tolerance, or regenerate it with the same fields | **200**, same response. One verified payment remains. |
| Reuse the event ID with different data | `New-TomatoSignedPayment -EventId $eventId -OrderId $orderId -Amount '249.51'` | **409 `PAYMENT_EVENT_CONFLICT`**. The recorded amount stays 249.50. |
| Use an incorrect signature | `New-TomatoSignedPayment -EventId 'evt_wrong_key' -OrderId $secondOrderId -Amount '249.50' -SigningKey '<different-local-key>'` | **401 `INVALID_PAYMENT_SIGNATURE`**. The second order remains unpaid. |
| Send a valid signature with a mismatched amount | `New-TomatoSignedPayment -EventId 'evt_mismatch' -OrderId $secondOrderId -Amount '249.51'` | **409 `PAYMENT_AMOUNT_MISMATCH`**. The second order remains unpaid. |

After receiving the first 200, send **GET** `{{baseUrl}}/api/orders/{{orderId}}` with **Bearer Token** `{{customerToken}}`, no custom headers, and no body. Expect **200**, `"status":"PLACED"`, and the same total. The payment and lifecycle changes are separate operations.

## Verify the lifecycle and ownership

Each row uses **POST** `{{baseUrl}}/api/orders/{{orderId}}/status`, `Content-Type: application/json`, and the specified body.

| Purpose | Auth and body | Expected result |
| --- | --- | --- |
| Verify another restaurant cannot accept a paid order | Bearer `{{otherRestaurantToken}}`, `{"status":"ACCEPTED"}` | **403 `FORBIDDEN`**, order stays `PLACED` |
| Accept the paid order as its owner | Bearer `{{restaurantToken}}`, `{"status":"ACCEPTED"}` | **200**, order becomes `ACCEPTED` |
| Continue the order lifecycle | Bearer `{{restaurantToken}}`, `{"status":"READY"}` | **200**, order becomes `READY` |
| Verify authentication still applies | **No Auth**, `{"status":"READY"}` | **401 `UNAUTHORIZED`**, order stays `READY` |
| Confirm the rejected webhooks did not pay the second order | Same endpoint with `{{secondOrderId}}`, Bearer `{{restaurantToken}}`, `{"status":"ACCEPTED"}` | **409 `ORDER_PAYMENT_REQUIRED`**, second order stays `PLACED` |

If you want to inspect the durable rows, you can run a read-only query in the Compose database using the existing project.

```powershell
docker --context desktop-linux compose exec -T postgres psql -X -U tomato -d tomato -c "SELECT order_id, event_id, amount, verified_at FROM tomato.verified_payments WHERE order_id IN ('<order-uuid>', '<second-order-uuid>');"
```

Expect one row for the paid order and zero for the second. Keep the local data volume in place.

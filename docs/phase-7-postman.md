# Phase 7 manual tracking guide

For targeted stale-location, outage, and restart checks, use the [Phase 7.1 requalification guide](phase-7.1-postman.md).

## Start an isolated local stack

Use a fresh PowerShell session in the repository. Confirm that host port 8077 is free or select a different port. This project uses its own PostgreSQL volume, Redis container and local signing keys.

```powershell
$phase7Project = 'tomato-phase7-' + [Guid]::NewGuid().ToString('N').Substring(0, 8)
$env:TOMATO_PORT = '8077'
$env:TOMATO_EVAL_ENABLED = 'true'
$env:TOMATO_PAYMENT_WEBHOOK_SECRET = [Guid]::NewGuid().ToString('N')
$key = New-Object byte[] 32
$rng = [Security.Cryptography.RandomNumberGenerator]::Create()
try { $rng.GetBytes($key) } finally { $rng.Dispose() }
$env:TOMATO_AUTH_JWT_SECRET_BASE64 = [Convert]::ToBase64String($key)
docker --context desktop-linux compose --env-file .env.example -p $phase7Project up --build --detach --wait
$baseUrl = "http://127.0.0.1:$env:TOMATO_PORT"
curl.exe -fsS "$baseUrl/actuator/health/readiness"
```

Expect `{"status":"UP"}`. The optional evaluator endpoint is enabled on this test instance. Keep actor credentials and webhook headers in private variables.

## Postman workflow

Create a private environment with `baseUrl` and the IDs and tokens below. Use separate tabs for the tracking stream and order or rider requests. Postman supports SSE responses in a normal HTTP request. [Postman SSE documentation](https://learning.postman.com/docs/use/send-requests/response-data/responses/#server-sent-events)

1. Send **POST** `{{baseUrl}}/api/eval/actors` with **No Auth** and raw JSON `{"riders":1,"restaurants":1,"customers":2,"near":{"lat":28.4744,"lng":77.504},"rider_capacity":2}`. From the **200** response save `riderId`, `riderToken`, `restaurantId`, `restaurantToken`, `customerToken` and `otherCustomerToken`.
2. Send **POST** `{{baseUrl}}/api/orders` with the owning customer's Bearer token, a fresh `Idempotency-Key`, and raw JSON `{"restaurant_id":"{{restaurantId}}","total":249.50,"delivery_lat":28.4944,"delivery_lng":77.504}`. Save the `id` from the **201** response as `orderId`.
3. Send **GET** `{{baseUrl}}/api/orders/{{orderId}}/track` in a separate tab with `Accept: text/event-stream` and Bearer token `{{customerToken}}`. Keep it open. Expect a **200** stream with a `PLACED` event. Open a duplicate tab with the same request to check two simultaneous subscribers.
4. Verify payment using `249.50` and `orderId`. Send the signed raw body to **POST** `/api/payments/webhook` and expect **200**. [Local PowerShell signer and Postman binary body procedure](phase-4-postman.md#generate-a-signed-webhook-with-windows-powershell-51)
5. Send **POST** `/api/orders/{{orderId}}/status` with `restaurantToken` and raw JSON `{"status":"ACCEPTED"}`. Wait for the stream to show `ACCEPTED`. Send **POST** `/api/riders/{{riderId}}/location` with `riderToken` and `{"lat":28.4744,"lng":77.504}` and expect **204**. Then send `{"status":"READY"}` to the order status endpoint with `restaurantToken`.
6. Use **GET** `/api/riders/{{riderId}}/offers` with `riderToken` until the response contains the order. Save the matching `offer_id` as `offerId`. The `READY` stream shows null rider fields during the pending offer. Send **POST** `/api/riders/{{riderId}}/offers/{{offerId}}/accept` as the rider with an empty body within 30 seconds of the offer. Expect **200** and a new `READY` snapshot with the rider's ID, live coordinates and ETA.
7. Send a rider location ping with `{"lat":28.4804,"lng":77.504}` and observe the location and ETA change. Send `{"status":"PICKED_UP"}` to the order status endpoint as the rider. With the same rider position, the ETA now uses the single leg to the destination, about 281 seconds at the default 20 km/h.
8. Stop location pings for at least 60 seconds and allow another refresh tick. The stream should show `rider_online:false` with the last location and its original `rider_location_updated_at`, plus a null ETA. The rider ID and `PICKED_UP` status persist. Send a fresh ping and watch the location, timestamp and ETA update.
9. Resend the tracking request with **No Auth**, the other customer's token, and the rider's token in separate tabs. Expect JSON **401**, **403**, and **403** respectively. With the original customer's token, use a malformed UUID for **400** and an unused valid UUID for **404**. Keep `Accept: text/event-stream` for each check.
10. Cancel one stream in Postman. Ping a new position, then resend the owner's request to observe a fresh `PICKED_UP` snapshot. Send `{"status":"DELIVERED"}` to the order status endpoint as the rider. Both streams should receive the final `DELIVERED` snapshot with `eta_seconds:0` and automatically close. A new authorized request shows the terminal snapshot and closes again.

Expect nearby changes to appear within a few seconds with the default polling interval. If the five-minute stream lifetime expires during the exercise, resend the tracking request with a still-valid JWT.

## Windows curl workflow

Use an isolated stack as above. Keep the shell open for making requests, and use a second terminal to observe the SSE response. The helper writes PowerShell JSON to curl's standard input, avoiding Windows native quoting differences.

```powershell
function Send-TomatoRequest {
    param([string]$Method, [string]$Path, [string]$Token,
          [hashtable]$Body, [string]$IdempotencyKey)

    $curlArgs = @('-fsS', '-X', $Method, "$baseUrl$Path")
    if ($Token) { $curlArgs += @('-H', "Authorization: Bearer $Token") }
    if ($IdempotencyKey) { $curlArgs += @('-H', "Idempotency-Key: $IdempotencyKey") }
    if ($null -eq $Body) {
        curl.exe @curlArgs
    } else {
        ConvertTo-Json -InputObject $Body -Compress | curl.exe @curlArgs -H "Content-Type: application/json" --data-binary '@-'
    }
    if ($LASTEXITCODE -ne 0) { throw "Request failed for $Path" }
}

$actors = Send-TomatoRequest POST '/api/eval/actors' -Body @{
    riders = 1
    restaurants = 1
    customers = 2
    near = @{ lat = 28.4744; lng = 77.504 }
    rider_capacity = 2
} | ConvertFrom-Json
$rider = $actors.riders[0]
$restaurant = $actors.restaurants[0]
$customer = $actors.customers[0]
$otherCustomer = $actors.customers[1]

$order = Send-TomatoRequest POST '/api/orders' $customer.token -IdempotencyKey ([Guid]::NewGuid().ToString('N')) -Body @{
    restaurant_id = $restaurant.id
    total = 249.50
    delivery_lat = 28.4944
    delivery_lng = 77.504
} | ConvertFrom-Json
$orderPath = "/api/orders/$($order.id)"
$riderPath = "/api/riders/$($rider.id)"
```

In the observation terminal, set the same `baseUrl` and the private `customerToken` and `orderId` variables, then start the stream. Copy the command into a third terminal to use two simultaneous subscribers if desired.

```powershell
curl.exe -i -N -H "Accept: text/event-stream" -H "Authorization: Bearer $customerToken" "$baseUrl/api/orders/$orderId/track"
```

After `PLACED` appears, paste the `New-TomatoSignedPayment` function from the [Phase 4 guide](phase-4-postman.md#generate-a-signed-webhook-with-windows-powershell-51) into the request shell and run the following in order. Pause for the `ACCEPTED` and `READY` snapshots before the next mutation where indicated. After requesting an offer, act within the offer's 30-second window.

```powershell
$signed = New-TomatoSignedPayment -EventId ('evt_' + [Guid]::NewGuid().ToString('N')) -OrderId $order.id -Amount '249.50'
curl.exe -fsS -H "Content-Type: application/json" -H "X-Signature: $($signed.Signature)" --data-binary "@$($signed.Path)" "$baseUrl/api/payments/webhook"
Send-TomatoRequest POST "$orderPath/status" $restaurant.token -Body @{ status = 'ACCEPTED' }
# Wait for ACCEPTED in the observation terminal.
Send-TomatoRequest POST "$riderPath/location" $rider.token -Body @{ lat = 28.4744; lng = 77.504 }
Send-TomatoRequest POST "$orderPath/status" $restaurant.token -Body @{ status = 'READY' }
# Wait for READY with null rider fields. Retry the GET if the offer has not appeared.
$offers = Send-TomatoRequest GET "$riderPath/offers" $rider.token | ConvertFrom-Json
$offer = $offers.offers | Where-Object order_id -eq $order.id | Select-Object -First 1
if ($null -eq $offer) { throw 'No offer yet. Repeat the offers GET.' }
Send-TomatoRequest POST "$riderPath/offers/$($offer.offer_id)/accept" $rider.token
# Wait for the accepted assignment and its READY ETA.
Send-TomatoRequest POST "$riderPath/location" $rider.token -Body @{ lat = 28.4804; lng = 77.504 }
# Observe movement and record the READY ETA before pickup.
Send-TomatoRequest POST "$orderPath/status" $rider.token -Body @{ status = 'PICKED_UP' }
# Observe the direct-to-destination ETA for the same rider position.
Start-Sleep -Seconds 63
# Expect false presence, the last location and timestamp, and null ETA.
Send-TomatoRequest POST "$riderPath/location" $rider.token -Body @{ lat = 28.4864; lng = 77.504 }
# Expect true presence, a fresh location and a recalculated ETA.
```

Verify JSON errors from separate short requests.

```powershell
curl.exe -i -H "Accept: text/event-stream" "$baseUrl$orderPath/track"
curl.exe -i -H "Accept: text/event-stream" -H "Authorization: Bearer $($otherCustomer.token)" "$baseUrl$orderPath/track"
curl.exe -i -H "Accept: text/event-stream" -H "Authorization: Bearer $($rider.token)" "$baseUrl$orderPath/track"
```

Expect **401**, **403**, and **403**. Use `Ctrl+C` in the observation terminal and reconnect with the same curl command to see the current snapshot. Then deliver from the request shell.

```powershell
Send-TomatoRequest POST "$orderPath/status" $rider.token -Body @{ status = 'DELIVERED' }
```

The observation terminal should display `DELIVERED` with `eta_seconds:0` and return to the PowerShell prompt by itself. Repeat the tracking GET to verify the same one-event response. To check cancellation, create a second order with a new idempotency key, start its stream, then update `status` to `CANCELLED` as the owner while it is `PLACED`. Expect `CANCELLED`, a null ETA, and stream closure.

## Redis degradation in the isolated stack

For a separate active assignment with a fresh heartbeat, pause only the isolated Redis container. Keep the stream open. Run this block from the request shell before delivering.

```powershell
docker --context desktop-linux compose --env-file .env.example -p $phase7Project pause redis
try { Start-Sleep -Seconds 8 }
finally { docker --context desktop-linux compose --env-file .env.example -p $phase7Project unpause redis }
```

During the pause the rider ID and lifecycle status remain visible, with null presence, location, location timestamp and ETA. If the heartbeat was still fresh when Redis resumed, the next successful refresh restores live tracking without another request. If the heartbeat expired, Redis can still return the retained point. Send another rider ping to restore presence and ETA.

After closing the test streams, stop only this Compose project with `docker --context desktop-linux compose --env-file .env.example -p $phase7Project down`. The named PostgreSQL volume is retained for inspection.

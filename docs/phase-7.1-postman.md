# Phase 7.1 tracking requalification

## Set up a separate local project

Open a new PowerShell session in the repository. The following uses a generated Compose project and an unused loopback port, leaving the Phase 7 manual project on port 8077 available.

```powershell
$phase71Project = 'tomato-phase71-' + [Guid]::NewGuid().ToString('N').Substring(0, 8)
$socket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
$socket.Start()
$env:TOMATO_PORT = [string]$socket.LocalEndpoint.Port
$socket.Stop()
$env:TOMATO_EVAL_ENABLED = 'true'
$env:TOMATO_RIDER_HEARTBEAT_TIMEOUT_SECONDS = '60'
$env:TOMATO_TRACKING_LAST_KNOWN_RETENTION_SECONDS = '86400'
$env:TOMATO_PAYMENT_WEBHOOK_SECRET = [Guid]::NewGuid().ToString('N')
$key = New-Object byte[] 32
$rng = [Security.Cryptography.RandomNumberGenerator]::Create()
try { $rng.GetBytes($key) } finally { $rng.Dispose() }
$env:TOMATO_AUTH_JWT_SECRET_BASE64 = [Convert]::ToBase64String($key)
$compose = @('--context', 'desktop-linux', 'compose', '--env-file', '.env.example', '-p', $phase71Project)
docker @compose up --build --detach --wait
$baseUrl = "http://127.0.0.1:$env:TOMATO_PORT"
curl.exe -fsS "$baseUrl/actuator/health/readiness"
```

In Postman set the private `baseUrl` to that port and complete steps 1–6 of the Phase 7 workflow to obtain a paid `READY` order with an accepted rider. To observe and reconnect two subscribers independently, use two Postman GET tabs or run the following in two terminals with the same `baseUrl`, `orderId` and private `customerToken`. [Actor, payment and assignment setup](phase-7-postman.md#postman-workflow)

```powershell
curl.exe -i -N -H "Accept: text/event-stream" -H "Authorization: Bearer $customerToken" "$baseUrl/api/orders/$orderId/track"
```

## Check timestamp, inactivity and outage

1. As the rider, send **POST** `/api/riders/{{riderId}}/location` with `{"lat":28.4804,"lng":77.504}`. Both subscribers should show `rider_online:true`, the point, a UTC `rider_location_updated_at`, and an ETA. Send the same point again after observing the event. Both should receive the new timestamp.
2. Stop pings for at least 60 seconds. Expect `rider_online:false`, the same point and timestamp, a null ETA and the same assignment. Close one subscriber, reopen it and compare its first snapshot to the other subscriber's current state.
3. Send a ping at a different location. Confirm `true`, a new point and a later timestamp. As soon as both streams show that fresh ping, pause and unpause only this project's Redis using the block below. Expect null presence, position, timestamp and ETA during the confirmed pause. After recovery, the same fresh point and timestamp should reappear without another ping if the 60-second heartbeat is still fresh.

```powershell
docker @compose pause redis
try {
    "Redis pause confirmed at $([DateTime]::UtcNow.ToString('o'))"
    Start-Sleep -Seconds 15
} finally {
    docker @compose unpause redis
    "Redis resumed at $([DateTime]::UtcNow.ToString('o'))"
}
```

Record UTC observation times alongside the SSE events to distinguish the confirmed pause from an earlier offline snapshot. The order status and accepted rider ID should persist across both cases.

## Check restarts, retention and terminal closure

- **App restart.** With the rider offline and the retained marker visible, run `docker @compose restart app`. Wait for readiness at `/actuator/health/readiness` and reconnect. Expect the same last-known point and timestamp while Redis still holds the key.
- **Redis restart.** Run `docker @compose restart redis` while a stream is active. Presence can temporarily become unknown. After recovery, Redis may have restored previously persisted data or may be empty. Check the marker and its source timestamp, then send a fresh ping and verify the current rider ID, new timestamp and ETA.
- **Expiration.** On this disposable project only, wait until the rider is offline and the retained point is visible. Set `$riderId` to this fixture's rider UUID, then run `docker @compose exec -T redis redis-cli PEXPIRE "tomato:rider:{locations}:last:$riderId" 1000`. Expect `1`. Within a few seconds the idle stream should show `false`, null point and timestamp, and the same assignment. This shortens the fixture's existing retention lease for the check.
- **Delivery.** As the rider, send `PICKED_UP` then `DELIVERED` to the order status endpoint, waiting for the pickup event before delivery. The final event has the same rider ID, null point, timestamp and presence, and zero ETA. The stream ends. Repeat on a new `PLACED` order with `CANCELLED` as its customer for a terminal event with null ETA.
- **Structured errors.** With the owner's token and `Accept: text/event-stream`, replace the tracking UUID with `not-a-uuid` for **400 `INVALID_REQUEST`** and a new valid UUID for **404 `NOT_FOUND`**. An unrelated customer's token returns **403** for the original order.

When finished, close the observation terminals and run `docker @compose down` from the session that created the disposable project. Its PostgreSQL volume remains available for inspection.

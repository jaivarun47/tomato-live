# Phase 10 demo guide

## Start the disposable Windows demo

Use Windows PowerShell, Docker Desktop with Linux containers, and Node.js 22.12 or newer. The browser tests use installed Google Chrome. From the repository root, run the following commands.

~~~powershell
Push-Location frontend
npm.cmd ci
Pop-Location
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\frontend\scripts\demo-stack.ps1
~~~

Open the loopback frontend URL printed by the script. Leave the private PowerShell session open for payment and admin steps. It has fresh process-scoped credentials for this project. The script assigns loopback ports to the API and frontend, enables evaluator provisioning and disables external AI. Type `exit` in the private shell to stop the frontend and remove its disposable Compose project, database volume and app image.

To run just the frontend against an existing authorised local backend, use its loopback port.

~~~powershell
$env:TOMATO_BACKEND_URL = 'http://127.0.0.1:8080'
Set-Location frontend
npm.cmd ci
npm.cmd run dev
~~~

Vite serves `http://127.0.0.1:5173` by default and proxies API, supported health probes and Swagger. Existing stacks need `TOMATO_EVAL_ENABLED=true` and `TOMATO_AUTH_JWT_SECRET_BASE64` set to use evaluator provisioning. Use the disposable demo for the walkthrough below.

## Walk through an order

1. In **Demo setup**, create two customers, one restaurant and one rider with capacity two. Leave the centre coordinates at the preset or choose a local centre. The workspace header selects the active actor.
2. Open **Rider** and select **Start simulated movement**. Wait for **Recent ping**. The same rider keeps moving while you switch workspaces.
3. Open **Customer** and select **Place order** with the nearby preset. The order appears in **Session orders**. **Retry same submission** repeats the saved request with its original idempotency key.
4. Expand **Test payment** in **Session orders**. Copy its command and run it from the repository root in the private shell.

   ~~~powershell
   .\frontend\scripts\pay-demo-order.ps1 -OrderId '<order-uuid>' -Amount 249.50
   ~~~

   Use the exact order total. The helper uses the shell’s `TOMATO_BACKEND_URL` and `TOMATO_PAYMENT_WEBHOOK_SECRET`. With another authorised local stack, pass `-BackendUrl 'http://127.0.0.1:<port>'` or set `TOMATO_BACKEND_URL` in the operator shell. Payment leaves the order **Placed** until the restaurant accepts it. To demonstrate the payment gate, attempt acceptance before payment and retry after the webhook acknowledges it.
5. In **Restaurant**, select the order, click **Accept paid order**, then **Mark ready**.
6. In **Rider**, wait for the dispatch offer and select **Accept offer** promptly. With the default settings, the offer expires after 30 seconds. **Assigned orders** updates after acceptance and an authenticated read.
7. In **Customer**, confirm **Assigned**, the rider’s location and a straight-line ETA. Select **Mark picked up** in **Rider**, then return to **Customer**. Observe the point and timestamp change on a subsequent ping.
8. In **Order support**, choose a sample question or type your own and select **Ask support**. Inspect the stage, delay reason, location, ETA and **Tools used**. The disposable demo returns **FALLBACK**.
9. In **Rider**, select **Mark delivered**. In **Customer**, confirm **Delivered** and **Stream closed**. Select **Stop movement** or end the rider session to stop pings. With an active order, pausing pings for about 60 seconds demonstrates the offline and retained-location states.
10. In the private shell, copy the CLI-issued admin token. Paste it into **Admin bearer token**, select **Attach admin token**, then clear the clipboard.

    ~~~powershell
    Set-Clipboard -Value $env:PHASE10_ADMIN_TOKEN
    # Run after pasting into the admin form
    Set-Clipboard -Value ''
    ~~~

    **Order inspection** lists known orders authorised by the backend and accepts individual UUIDs. Readiness and liveness are live probes. The Phase 9 figures describe the committed benchmark.

Recreating demo actors replaces the browser’s demo sessions and order list. Reloading clears frontend sessions. For a clean database, exit the private shell and launch a fresh disposable demo.

## Run the checks

~~~powershell
Push-Location frontend
npm.cmd ci
npm.cmd run typecheck
npm.cmd run lint
npm.cmd test
npm.cmd run build
Pop-Location
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\frontend\scripts\demo-stack.ps1 -Qualify
~~~

The qualification command also builds production assets. It checks the running OpenAPI paths and drives the walkthrough in Chrome against the isolated backend. Screenshots are written to `target\phase10`.

## Prepare same-origin hosting

Run `npm.cmd ci` and `npm.cmd run build` in `frontend`. Publish `frontend/dist` as static files. Route `/api/*`, `/actuator/health/readiness`, `/actuator/health/liveness`, `/docs`, `/swagger-ui/*` and `/v3/api-docs*` to the backend before the static fallback. Preserve bearer headers, webhook request bodies and event-stream content types. Disable buffering for the tracking endpoint and allow its keepalives and existing connection lifetime through the proxy.

`TOMATO_BACKEND_URL` selects the server-side Vite target for `dev` and `preview`. `VITE_API_BASE_URL` is a public, optional build-time prefix used by the API, health and docs links. Leave it empty for same-origin hosting at the root. A common reverse-proxy path prefix also works when the proxy strips it before forwarding. Keep JWT signing keys, payment keys, database credentials and provider keys out of `VITE_*` settings.

Default public hosting keeps evaluator provisioning disabled unless the evaluation explicitly requires it. Payment requires a local operator and loopback backend. The admin role requires a token issued by the private CLI with the target database and signing configuration. Production authentication and public demo provisioning policy belong to the deployment phase.

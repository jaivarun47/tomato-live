# Phase 10 demo guide

## Start the disposable Windows demo

Use Windows PowerShell, Docker Desktop with Linux containers, and Node.js 22.12 or newer. The browser tests use installed Google Chrome. From the repository root, run the following commands.

~~~powershell
Push-Location frontend
npm.cmd ci
Pop-Location
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\frontend\scripts\demo-stack.ps1
~~~

Open the loopback frontend URL printed by the script. The private operator shell holds an invitation generated for this disposable project. Use `Set-Clipboard -Value $env:TOMATO_DEMO_ADMISSION_CODE` in that shell to copy it privately, then paste it into the browser and clear the clipboard. The evaluator can use the browser for every step after receiving the invitation. Type `exit` in the operator shell when finished to stop the frontend and remove the disposable Compose project, database volume and app image.

To run just the frontend against an existing authorised local backend, use its loopback port.

~~~powershell
$env:TOMATO_BACKEND_URL = 'http://127.0.0.1:8080'
Set-Location frontend
npm.cmd ci
npm.cmd run dev
~~~

Vite serves `http://127.0.0.1:5173` by default and proxies API, supported health probes and Swagger. Scoped demo admission requires the scoped runtime settings below. Use the disposable launcher for the local walkthrough.

## Walk through a scoped order

1. In **Demo setup**, enter the invitation and select **Start demo session**. Admin is now restricted to this scope. The screen shows when it expires. Create two customers, one restaurant and one rider with capacity two. Provisioning is one-time. The workspace header selects the active actor.
2. Open **Rider** and select **Start simulated movement**. Wait for **Recent ping**. The same rider keeps moving while you switch workspaces.
3. Open **Customer** and select **Place order** with the nearby preset. The order appears in **Session orders**. **Retry same submission** repeats the saved request with its original idempotency key.
4. To observe payment gating, try accepting the unpaid order in **Restaurant**. Then open **Admin → Simulated payments**, find the order and select **Simulate payment**. Confirm **Payment verified**. The backend generates and verifies a signed test event using the persisted amount. The order stays **Placed** until the restaurant accepts it.
5. In **Restaurant**, select the order, click **Accept paid order**, then **Mark ready**.
6. In **Rider**, wait for the dispatch offer and select **Accept offer** promptly. With the default settings, the offer expires after 30 seconds. **Assigned orders** updates after acceptance and an authenticated read.
7. In **Customer**, confirm **Assigned**, the rider’s location and a straight-line ETA. Select **Mark picked up** in **Rider**, then return to **Customer**. Observe the point and timestamp change on a subsequent ping.
8. In **Order support**, choose a sample question or type your own and select **Ask support**. Inspect the stage, delay reason, location, ETA and **Tools used**. The disposable demo returns **FALLBACK**.
9. In **Rider**, select **Mark delivered**. In **Customer**, confirm **Delivered** and **Stream closed**. The in-transit support answer is marked historical with its original evidence. Select **Ask support** again for the new state.
10. Select **Stop movement** in Rider or **End demo session** in Admin to clear the working session in this tab. With an active order, pausing pings for about 60 seconds demonstrates offline and retained-location states.

Reloading, switching execution realms or ending the session clears the browser’s credentials. It does not delete or revoke the retained backend session. If a provisioning response is lost after the server created actors, the browser cannot recover those credentials. End the browser session and start another if admission limits allow.

## Prepare an evaluator invitation

1. For an authorised HTTPS evaluation deployment, inject independently generated values for `TOMATO_DEMO_JWT_SECRET_BASE64`, `TOMATO_DEMO_PAYMENT_SECRET` and `TOMATO_DEMO_ADMISSION_CODE` through private backend runtime configuration. Use a Base64 key with at least 32 random bytes, and high-entropy payment and invitation strings of at least 32 characters. Enable `TOMATO_DEMO_ENABLED` and `TOMATO_DEMO_ADMISSION_ENABLED` only when admission is intended. Both default to false.
2. Send the frontend URL and the invitation privately to the evaluator before the walkthrough. Send the invitation separately from the URL. Keep it out of public instructions, source, recorded logs and frontend build settings. The invitation grants only access to a fresh restricted scope. Legacy JWT signing keys, payment secrets and CLI admin tokens stay with the operator.
3. The evaluator opens the URL, selects **Enter invitation**, and follows the browser walkthrough. No live operator step is needed. Grant expiry and active and retained session limits apply. Retire the invitation after the evaluation window by disabling admission or rotating the backend invitation through the normal runtime configuration process.

## Legacy operation

Choose **Switch to legacy** for the original evaluator hook and terminal-assisted workflow. Existing stacks need `TOMATO_EVAL_ENABLED=true` and the legacy JWT key. For a legacy order, **Test payment** shows the original local operator command with that order ID and amount. The legacy Admin panel accepts an administrator token issued through the private `issue-admin` command. See the [legacy administrator guide](phase-2-postman.md) and [signed webhook guide](phase-4-postman.md).

## Run the Simulator

For a disposable local stack, start the launcher with `-Simulator`. For an approved deployment, the independent `TOMATO_DEMO_SIMULATOR_ENABLED` flag defaults to `false`. It requires `TOMATO_DEMO_ENABLED=true` and a valid scoped Admin session. Admission retains its own flag.

1. Redeem the invitation, open **Simulator**, and choose **Smoke** for the shortest real workload. Review the actor counts, order target and submission window. The Simulator provisions its own actors.
2. Select **Start simulation**. Watch the lifecycle chart and measured latencies. You can switch workspace while the server runs. The tab can return to reports while it still holds the owning Admin grant.
3. Select **Cancel simulation** and confirm to stop it cooperatively. Wait for the partial report and verified cleanup. For a finished run, select **Export JSON report**. Past reports remain under **Session reports** while the managing session is eligible.

Manual Admin has a session-level inference preference. The Simulator starts in deterministic mode and can permit inference on at most three support samples per run. The global provider flag, time budget and concurrency limit still apply. The report shows actual AI and fallback outcomes.

The app holds one simulation slot through verified cleanup. A run expires at the earlier of the Admin session expiry and its six-minute deadline. A refresh clears the tab's memory-only grant, while the server continues the workload until completion, cancellation or expiry. Export reports before losing access to that grant. [Phase 10.2C report](phase-10.2c-report.md)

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

The qualification command also builds production assets. It checks the running OpenAPI paths and drives both execution realms and the Simulator in Chrome against the isolated backend. Screenshots are written to `target\phase10.2c`. The [Phase 10.2A reproduction commands](phase-10.2a-report.md#qualification-and-reproduction) build the exact `898cd62` archive and run backend qualification with Java 21 and rollback enabled.

## Prepare same-origin hosting

Run `npm.cmd ci` and `npm.cmd run build` in `frontend`. Publish `frontend/dist` as static files. Route `/api/*`, `/actuator/health/readiness`, `/actuator/health/liveness`, `/docs`, `/swagger-ui/*` and `/v3/api-docs*` to the backend before the static fallback. Preserve bearer headers, webhook request bodies and event-stream content types. Disable buffering for the tracking endpoint and allow its keepalives and existing connection lifetime through the proxy.

`TOMATO_BACKEND_URL` selects the server-side Vite target for `dev` and `preview`. `VITE_API_BASE_URL` is a public, optional build-time prefix used by the API, health and docs links. Leave it empty for same-origin hosting at the root. A common reverse-proxy path prefix also works when the proxy strips it before forwarding. Keep JWT signing keys, payment keys, database credentials and provider keys out of `VITE_*` settings.

The same-origin proxy must forward `X-Demo-Invitation` and bearer headers and stream both tracking paths without buffering. The scoped workflow does not depend on the legacy evaluator flag. Keep public admission off until the target deployment passes its own migration, header forwarding and SSE checks.

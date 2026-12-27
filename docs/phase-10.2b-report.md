# Phase 10.2B scoped browser demo

Starting revision `44c80e2` on `phase-10.2`. The exact legacy rollback baseline is `898cd626ad23f716ea30d4a0eae4f7956a68c19d`.

## Implementation

- The four existing workspaces now default to **Scoped demo**. The evaluator enters an invitation, receives the restricted Admin grant, and provisions the session’s customer, restaurant and rider actors. Actor selectors show the scoped identities and the rider workspace shows capacity. Session expiry appears in Setup and Admin. An expired or rejected grant clears scoped state and returns to admission.
- The restricted Admin reads `GET /api/demo/admin/orders`, which selects the verified token’s scope and joins the persisted payment record. The panel shows amount, status and payment evidence. Its action calls the existing `POST /api/demo/orders/{id}/payments/simulate`. The server signs and verifies its own test event and gets the amount from the locked order. Browser replays use the same server event identity.
- The scoped API client routes all order and rider operations to `/api/demo`. The existing role permissions, ownership, idempotency, restaurant payment gate, asynchronous dispatch and capacity checks remain authoritative. **Switch to legacy** opens the prior frontend path in a fresh in-memory realm.
- `/api/demo/orders/{id}/track` uses the same SSE lifecycle, ETA, keepalive, reconnect and terminal closure as legacy. Scope is carried from the verified customer principal through the subscription, scoped SQL refresh and Redis rider lookup. The polling loop groups subscriptions by scope and closes a scope’s streams if its session expires.
- `/api/demo/support/ask` resolves the customer’s owned order in one scope before invoking the existing evidence and AI orchestration. Tools use that evidence and the corresponding Redis location namespace. The frontend preserves the original evidence timestamp and marks a previous answer historical after lifecycle progress. The disposable qualification uses deterministic fallback.

The implementation uses the Phase 10.2A migrations and adds no schema or dependency changes. Compose forwards the scoped flags, limits and backend-only credentials. Both demo flags remain false by default. The [browser and invitation guide](phase-10-guide.md) describes evaluator handoff and same-origin hosting.

## Qualification

The backend tests use disposable PostgreSQL and Redis containers. The browser suite uses a separate disposable Compose project on loopback and drives the real backend in Chrome with external AI disabled.

Temurin 21.0.12.1 passed **142 backend tests** in **4 minutes 33 seconds**, including 18 unit and 124 integration tests, with zero failures, errors or skips. The frontend TypeScript check, ESLint, production build and all **20 Vitest tests** passed. Chrome passed **9 Playwright checks in 30.5 seconds** and the running OpenAPI specification advertised all 16 checked paths. Local logs are `target/phase10.2b/java21-verify.log` and `target/phase10.2b/browser-qualified.log`.

Coverage includes:

- Scoped invitation, provisioning, unpaid restaurant rejection, idempotent placement, Admin-triggered signed payment and payment replay, assignment, pickup and delivery.
- Movement, freshness and ETA over scoped SSE, a fresh subscription after changing the active customer, stream closure on delivery and historical support evidence after delivery.
- Multiple scoped sessions at the same coordinates. Server listing, payment, track and support checks reject foreign scope access. Scoped and legacy tokens remain confined to their own execution realms.
- Invitation rejection, session expiry, fresh admission after browser expiry, active-session limits and credential-free production assets.
- The legacy Chrome walkthrough, actual external-webhook contract tests and Phase 10.2A isolation regressions.

The rollback rehearsal passed. Maven launched the candidate, the unmodified archive-built `898cd62` JAR and the restored candidate against the same disposable PostgreSQL and Redis stores. The baseline JAR’s SHA-256 was `1fa920576c1cb822e0e9d8fd22ff4c028a822eb13ff933c2d401b5764cf6bd77`. The legacy binary completed a legacy paid order through assignment while leaving the pending demo order, verified payment, dispatch job and migration history untouched. The restored candidate processed that demo job and cleared it on assignment.

### Chrome screenshots

Local artifacts appear under `target/phase10.2b/`. The scoped captures show the invitation form before entry, the verified Admin payment, live tracking with fallback support and delivered tracking beside its historical response. Their filenames are `scoped-01-invitation.png`, `scoped-02-payment-verified.png`, `scoped-03-live-tracking.png` and `scoped-04-delivered-history.png`.

## Reproduction

Use PowerShell at the repository root. Set `JAVA_HOME` to a Java 21 JDK and start Docker Desktop with Linux containers. Build the exact baseline from an archive following the [Phase 10.2A baseline instructions](phase-10.2a-report.md#qualification-and-reproduction). Set `$baseline` to the absolute path of that archive-built JAR. Then run:

~~~powershell
$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine'
.\mvnw.cmd -B -ntp "-Dphase102.baseline.jar=$baseline" verify
Push-Location frontend
npm.cmd ci
npm.cmd test
npm.cmd run typecheck
npm.cmd run lint
npm.cmd run build
Pop-Location
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\frontend\scripts\demo-stack.ps1 -Qualify
~~~

The browser launcher generates ephemeral secrets and tears down only its own Compose project. Its private CLI admin is used by the separate legacy regression. The scoped walkthrough uses its invitation and scoped actor credentials.

## Changed files

| Location | Files |
| --- | --- |
| Configuration | `.env.example`, `compose.yaml` |
| Documentation | `README.md`, `docs/phase-10-guide.md`, `docs/phase-10.2b-report.md` |
| Frontend | `frontend/src/api.ts`, `frontend/src/app.tsx`, `frontend/src/customer.tsx`, `frontend/src/demo.tsx`, `frontend/src/session.ts`, `frontend/src/types.ts` |
| Browser qualification | `frontend/playwright.config.ts`, `frontend/scripts/demo-stack.ps1`, `frontend/tests/demo.pw.ts` |
| Backend Order | `DemoAdminOrdersController.java`, `DemoOrders.java` |
| Backend Support | `SupportController.java`, `SupportRepository.java`, `SupportService.java`, `SupportTools.java` |
| Backend Tracking | `TrackingController.java`, `TrackingProjection.java`, `TrackingSnapshots.java`, `TrackingStreams.java`, `TrackingSubscription.java` |
| Backend qualification | `src/test/java/com/tomato/live/demo/DemoIsolationIT.java`, `src/test/java/com/tomato/live/tracking/TrackingSubscriptionTest.java` |

## Remaining limitations

Credentials live in the tab. Reloading or ending a session clears local state. The server retains existing records, and credentials from a lost actor response cannot be recovered. Admission remains subject to the retained-session cap. The Simulator, automatic deletion and per-session AI controls remain outside this phase. Deployment qualification must separately verify the target database migration role, HTTPS forwarding of the invitation and bearer headers, and unbuffered SSE.

**Recommendation — PASS for Phase 10.2 deployment with admission disabled and PASS for Phase 10.2C development.** Enable admission after the target environment passes its smoke check. The working branch remains at `44c80e2` with 27 modified or added files. The work is unstaged and local.

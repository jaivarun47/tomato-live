# Phase 10 integrated demonstration frontend

Phase 10 adds an independently runnable React and TypeScript frontend in `frontend/`. Vite proxies same-origin browser requests during development. Native Fetch and React state cover API calls, streaming and role sessions. The Spring Boot backend at baseline `f7978b1` remains the source of truth for ownership, payment, order transitions, assignment, rider presence and support evidence.

| Workspace | Implemented workflow |
| --- | --- |
| Demo setup | Configurable evaluator customer, restaurant and rider provisioning, per-role actor selection, in-memory sessions, expired or rejected session handling |
| Customer | Restaurant and order presets, idempotent placement, local operator-assisted test payment, cancellation while placed, session orders, authenticated tracking, schematic coordinates, ETA, location freshness and grounded support |
| Restaurant | Reads known orders, accepts paid orders, marks orders ready, cancels eligible orders and displays backend rejection messages |
| Rider | Capacity, manual location and opt-in five-second movement, offer polling and acceptance, assignment inspection, pickup and delivery |
| Admin | Private CLI token attachment, authenticated read-only order inspection, readiness and liveness, Swagger, and historical Phase 9 results |

## Data flow and security

Role tokens stay in browser memory and travel in bearer headers. The backend verifies signatures and ownership. The browser reads JWT claims to identify the session and schedule expiry. A rejected token ends its active use. The restaurant, rider and admin order queues display records after an authenticated read or mutation. Session order IDs are shared within the browser and each role’s authorisation comes from the API.

The payment command passes an order UUID and total to a local PowerShell script, which signs the exact webhook body using the operator shell’s secret and submits to a loopback origin. Existing signature verification, payable-state checks and amount validation apply.

Fetch consumes the backend’s tracking events with bearer authentication. Each connection has an idle timer and an abort signal. A failed stream gets up to four retries with backoff. A terminal snapshot stops the stream. Changing the customer or selected order, ending a session or unmounting cancels its subscription. The rider’s polling and movement each use one abortable loop and stay active across workspace changes.

The schematic plots rider and destination coordinates. The displayed ETA comes from the backend’s straight-line estimator. The support panel displays its actual answer, response mode and evidence.

## Verification

| Check | Result |
| --- | --- |
| Clean npm lockfile install | Passed |
| TypeScript and ESLint | Passed |
| Frontend unit tests | 12 passed, covering request construction, errors, sessions, idempotency, cancellation, coordinate generation and SSE parsing and reconnection |
| Vite production build | Passed |
| Running OpenAPI | All 10 demo paths present |
| Interactive Windows launcher | Frontend HTTP 200 and proxied readiness UP |
| Chrome integration | 4 passed, covering paid delivery across all four workspaces, idempotent retry, unpaid rejection, asynchronous offer acceptance, movement and ETA, deterministic support, terminal SSE closure, ownership and expiry, rider timer cleanup, mobile layout and production asset credential scan |

Chrome drove the real Spring Boot application, PostgreSQL and Redis in a disposable Compose project with external AI disabled. The backend regression suite at the baseline had 135 passing tests. Phase 10 changed no backend source or configuration, so this phase did not rerun that suite. The prior genuine Gemini qualification belongs to Phase 8.1.

npm reported an ESLint 9 deprecation warning and an install-script notice for esbuild. Installation, linting, tests and the production build passed.

The browser run captured initial setup, live tracking and support, final delivery and mobile layout under `target/phase10/`. The screenshots and other generated artifacts are Git-ignored.

## Phase 10 manual walkthrough

The project owner reported a successful manual walkthrough of all four workspaces. This is the manual Phase 10 result. The Phase 10.1 checks below record a separate automated run.

## Phase 10.1 support evidence

Each answer shows the backend’s `evidence_at` timestamp in the browser’s local time, alongside the recorded order status, rider assignment and supporting facts. The support response stays intact when an authenticated order read or tracking event shows later lifecycle progress or a newly assigned rider. The panel marks that response **Historical response** and invites the customer to ask again. A successful explicit request replaces the answer.

An order change clears the selected order’s support panel. A customer session change clears the workspace. The old request is aborted in either case and a reply is accepted only for the order it requested. A delayed reply for the same order can arrive already historical. The comparison accounts for lagging order reads or tracking events, using the backend’s one-way lifecycle and accepted assignment contract.

Location, rider presence and ETA remain point-in-time evidence in the answer. Updates to those fields belong to Live tracking and do not trigger support calls. The historical label depends on observed status or assignment progression. It has no time-based expiry and cannot detect a change in rider identity from the support response’s assignment boolean.

| Phase 10.1 automated check | Result |
| --- | --- |
| TypeScript and ESLint | Passed |
| Vitest | 20 passed across two files, including 8 new evidence comparison tests |
| Vite production build | Passed |
| Running OpenAPI | All 10 demo paths present |
| Playwright in Chrome | 7 passed in 25.8 seconds |

The browser qualification used a disposable Compose stack with external AI disabled. The paid walkthrough verified that the in-transit answer and evidence remained intact after delivery, that the panel marked the answer historical, and that a fresh request returned delivered evidence. The request counter confirmed that delivery did not trigger a support call. Three delay tests held actual backend replies in the browser and verified order switching, customer switching, and arrival after cancellation.

The local `target/phase10/customer-delivered.png` screenshot shows terminal tracking alongside the historical answer.

~~~powershell
Push-Location frontend
npm.cmd test
npm.cmd run typecheck
npm.cmd run lint
Pop-Location
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\frontend\scripts\demo-stack.ps1 -Qualify
~~~

Phase 10.1 changes `frontend/src/customer.tsx`, adds `frontend/src/support-evidence.ts` and `frontend/tests/support-evidence.test.ts`, and extends `frontend/tests/demo.pw.ts`. There are no backend, API contract or dependency changes.

## Changed files

| Files | Purpose |
| --- | --- |
| `README.md`, `docs/phase-10-report.md`, `docs/phase-10-guide.md` | Setup, implementation, verification and deployment guidance |
| `frontend/.gitignore`, `frontend/index.html`, `frontend/package.json`, `frontend/package-lock.json`, `frontend/tsconfig.json`, `frontend/vite.config.ts`, `frontend/eslint.config.js`, `frontend/playwright.config.ts` | Build, locked dependencies, local proxy, lint, test runner and ignores |
| `frontend/src/main.tsx`, `frontend/src/app.tsx`, `frontend/src/style.css`, `frontend/src/ui.tsx` | App shell, styling and shared UI |
| `frontend/src/customer.tsx`, `frontend/src/operations.tsx` | Customer workflow and restaurant, rider and admin operations |
| `frontend/src/api.ts`, `frontend/src/types.ts`, `frontend/src/session.ts`, `frontend/src/hooks.ts`, `frontend/src/sse.ts` | Typed API, sessions, idempotency, rider loops and authenticated streaming |
| `frontend/scripts/demo-stack.ps1`, `frontend/scripts/pay-demo-order.ps1` | Disposable qualification and local signed payment |
| `frontend/tests/supporting.test.ts`, `frontend/tests/demo.pw.ts` | Frontend unit and Chrome integration tests |

## Remaining scope

The registry holds order IDs observed within the current browser session. It supports individual UUID lookup in the restaurant, rider and admin workspaces. Reloading clears sessions and the registry. Payment depends on a private local operator. Live inference and production hosting are outside this qualification. [Manual walkthrough and hosting instructions](phase-10-guide.md)

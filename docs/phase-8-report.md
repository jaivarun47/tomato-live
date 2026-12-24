# Phase 8 grounded customer support

## Summary and request flow

`POST /api/support/ask` answers questions about the authenticated customer's own order. It combines committed PostgreSQL order, payment and dispatch facts with the same Redis tracking projection used by SSE. Optional model inference composes the answer from approved evidence-backed lines. The endpoint can render a deterministic answer with the same evidence whenever model inference is disabled or fails.

The implementation starts from clean Git baseline `53d9365`. The original product brief names the endpoint and requires grounded order and delay answers. It does not prescribe a support payload. Phase 8 uses the request fields from the implementation brief and the response below. The existing lifecycle, dispatch transactions, webhook verification, and rider presence rules supply the source facts.

1. Spring Security verifies the Bearer JWT and the customer role. MVC validates the body. The support query scopes the read to the authenticated customer UUID and requested order UUID. A denied request never reads Redis or calls a provider.
2. A single PostgreSQL statement captures the committed order, verified-payment row, current dispatch offer or assignment, and order timestamps. The same statement evaluates expiration using PostgreSQL time. A separate existence check distinguishes 403 from 404 on denied reads.
3. The support tools assemble and memoize the derived evidence once per request. The tracking tool reuses the SSE position, freshness and ETA logic on the captured assignment. The classifier uses that evidence to determine the fulfilment stage and any observable impediment.
4. With a configured provider and an available slot, the agent sends the customer question, receives allowlisted function calls and supplies their scoped results. Only a composition of approved answer lines can become the AI answer. Every structured response field comes from the server.
5. Established facts and the deterministic renderer remain available if the provider returns a failure, timeout, invalid payload, unsupported tool, or unacceptable answer.

## HTTP contract

Send an owning customer's `Authorization: Bearer <token>` and `Content-Type: application/json`.

```json
{"order_id":"4d341161-0561-42b8-89dd-7e0c8126ebbb","question":"Where is my order and why is it late?"}
```

A question must be non-blank and at most 500 characters. Success returns HTTP 200. For example, a paid order waiting for the restaurant can produce the following fallback response.

```json
{
  "order_id": "4d341161-0561-42b8-89dd-7e0c8126ebbb",
  "answer": "Payment is verified and the order is awaiting restaurant acceptance. A current arrival estimate is unavailable. There is no promised delivery time on record, so I cannot tell whether it is late.",
  "order_status": "PLACED",
  "fulfilment_stage": "AWAITING_RESTAURANT",
  "delay_reason": null,
  "lateness": "NO_PROMISED_DEADLINE",
  "payment_verified": true,
  "dispatch_state": "NOT_READY",
  "evidence_at": "2026-12-24T10:30:21.162Z",
  "evidence": {
    "rider_assigned": false,
    "rider_online": null,
    "location_state": "NOT_APPLICABLE",
    "rider_location_updated_at": null,
    "eta_seconds": null
  },
  "tools_used": ["get_order_status", "get_dispatch_status", "get_tracking_snapshot", "classify_delay"],
  "response_mode": "FALLBACK"
}
```

`evidence_at` is the UTC timestamp of the PostgreSQL snapshot. The tracking tool reads Redis immediately after that snapshot. `rider_location_updated_at` is the original UTC time of the current or retained point. `location_state` is `FRESH`, `LAST_KNOWN`, `UNAVAILABLE` or `NOT_APPLICABLE`. `rider_online` is `true` with fresh presence, `false` when Redis is healthy and the rider lacks fresh presence, and `null` when it is unknown or inapplicable. `eta_seconds` is a nullable straight-line estimate in seconds, with zero on delivery. Support exposes freshness and available ETA. The existing owned SSE endpoint carries the coordinates. Terminal support and tracking clear live fields.

| HTTP status | Error code |
| --- | --- |
| 400 | `MALFORMED_JSON` for invalid JSON, field types or UUID syntax. `VALIDATION_FAILED` for missing fields or invalid question length/content. |
| 401 | `UNAUTHORIZED` for missing or invalid Bearer JWT. |
| 403 | `FORBIDDEN` for a disallowed role or an order owned by another customer. |
| 404 | `NOT_FOUND` for an unknown order. |

The existing `status`, `code`, `message`, `path` and `violations` error envelope applies. The generated OpenAPI operation is available at `/docs` and `/v3/api-docs`.

## Tools and classification

The four function names are fixed and accept the empty JSON object `{}`. The support scope contains the server-authorized IDs. The provider supplies no IDs or other tool arguments.

| Function | Evidence |
| --- | --- |
| `get_order_status` | Committed PostgreSQL lifecycle, verified payment, time of creation and latest state update. |
| `get_dispatch_status` | `NOT_READY`, `AWAITING_ASSIGNMENT`, `OFFER_PENDING`, `OFFER_EXPIRED`, `ASSIGNED` or `COMPLETED` from the current offer, its timestamp, and expired offer records. |
| `get_tracking_snapshot` | The Phase 7.1 projection, including known assignment, presence, freshness, original point time and ETA. Coordinates, identities and credentials stay out of tool results sent to the provider. |
| `classify_delay` | Deterministic stage, current impediment and approved response lines derived from the three evidence tools. |

The classifier applies these rules in order.

1. `DELIVERED` and `CANCELLED` are terminal and get no delay reason. A delivered order retains historical assignment evidence.
2. `PLACED` is `AWAITING_PAYMENT` or `AWAITING_RESTAURANT` based on payment verification. `ACCEPTED` is `PREPARING`. These are normal stages with a null delay reason.
3. `READY` with a valid pending offer is `AWAITING_OFFER_ACCEPTANCE`. Without an accepted assignment or valid offer it is `AWAITING_RIDER`. An elapsed offer deadline or an earlier expired offer yields `OFFER_EXPIRED` only while the order is still waiting for assignment. A valid current offer takes precedence over an earlier expiry.
4. `READY` with an accepted assignment is `RIDER_ASSIGNED`. `PICKED_UP` is `IN_TRANSIT`. For either stage, unknown Redis presence yields `TRACKING_UNAVAILABLE`, known offline presence with a retained point yields `RIDER_LOCATION_STALE`, and known offline presence without one yields `RIDER_LOCATION_UNAVAILABLE`. Fresh presence yields a null delay reason.

An impediment describes what the system observed. A stale marker cannot establish whether a rider moved or why tracking stopped. The order schema provides no promised deadline, so the agent cannot confirm lateness and always includes that caveat. There are no additional elapsed-time heuristics, traffic estimates or inferred external causes.

## Optional provider and execution controls

The HTTP adapter appends `/chat/completions` to the configured API base. The provider must support OpenAI-compatible Chat Completions with function `tools`, required or automatic `tool_choice`, tool call IDs and `max_completion_tokens`. The first request requires a tool call. Subsequent requests carry the normalized assistant call followed by JSON tool results linked by `tool_call_id`. `classify_delay` must be requested and supplied before an AI answer can be accepted. Model-requested executions use the same request-local tool results, keeping their evidence aligned with the customer response. [Function calling](https://developers.openai.com/api/docs/guides/function-calling) · [Chat Completions request contract](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)

Phase 8.1 preserves `extra_content.google.thought_signature` when a validated tool call carries it. Each non-blank string is limited to 16,384 characters and stays on its originating assistant tool call. Prior assistant messages keep their signatures throughout the request's conversation. The adapter forwards only that field and discards unrelated provider metadata. Missing signatures continue through the ordinary unsigned flow. A malformed or oversized signature takes the existing fallback path. The 32 KiB provider response limit and the existing tool, deadline, answer-validation and concurrency checks still apply.

Use `https://generativelanguage.googleapis.com/v1beta/openai/` for Gemini. Manual discovery found `gemini-3.5-flash-lite` and confirmed a signed initial tool call. Model availability depends on the account. This observation preceded Phase 8.1 and did not validate an end-to-end Tomato Live request. [Gemini OpenAI compatibility](https://ai.google.dev/gemini-api/docs/openai) · [Gemini thought signatures](https://ai.google.dev/gemini-api/docs/thought-signatures)

The model selects and orders complete, approved lines. The server checks each line, all required facts, duplicates and length before displaying the composition. The deterministic fallback renders the required lines in a fixed order. Both modes use the same evidence. `tools_used` records unique actual backend tool executions, including the classifier's dependencies, regardless of inference mode. A provider answer that omits grounding or adds a sentence such as an invented ETA is rejected.

| Setting | Default | Behavior |
| --- | --- | --- |
| `TOMATO_SUPPORT_AI_ENABLED` | `false` | Opt in to external inference. |
| `TOMATO_SUPPORT_AI_BASE_URL` | blank | HTTPS API base. Plain HTTP is limited to explicit loopback addresses for local tests. Redirects are disabled. |
| `TOMATO_SUPPORT_AI_API_KEY` | blank | Set privately through the server's environment or secret store. |
| `TOMATO_SUPPORT_AI_MODEL` | blank | Select a model supporting the protocol. |
| `TOMATO_SUPPORT_AI_TIMEOUT_SECONDS` | `15` | Total model budget from request start, 1–30 seconds. Each exchange respects the time remaining, including stalled response bodies. |
| `TOMATO_SUPPORT_AI_MAX_TOOL_ROUNDS` | `3` | 1–5 tool-call rounds, with a fixed cap of eight model tool calls per question. |
| `TOMATO_SUPPORT_AI_MAX_CONCURRENT` | `8` | 1–32 simultaneous model flows per app instance. A full pool returns a fallback without queuing for the provider. |

Provider completions are capped at 512 requested tokens and a 32 KiB response body. Tool call IDs and exact empty argument objects are validated. Customer text and model replies are untrusted. The backend has no model-driven database write, arbitrary query, filesystem, shell or arbitrary URL tool. It does not send application identity, raw coordinates, internal records or its secrets in tool results. The configured provider sees customer question text and minimized facts, and only the server sends its provider credential. The app does not log raw questions, provider messages or credentials.

Provider calls use the captured facts and hold no database locks or transactions. An order can change while inference runs, so the request may describe its earlier `evidence_at` view. The app does not combine multiple PostgreSQL states or replace a later tool result with a new read during the flow. JDK HTTP timeouts and the Redis client timeout bound optional dependencies under their respective budgets. The support endpoint shares the core database and HTTP connector, and the provider has no readiness or liveness check.

## Observability

Micrometer records `tomato.support.requests` for calls reaching the support service, `tomato.support.responses` by `mode`, `tomato.support.model.outcomes` by fixed result category, `tomato.support.tools` by tool name, and `tomato.support.latency`. JWT and MVC errors use the existing HTTP observability. Metrics contain no identities, questions, locations or provider messages.

Phase 8.1 adds `tomato.support.model.failures` tagged by a fixed `reason` and a one-based `exchange` from 1 to 6. A single application log for the failed attempt includes the same fields and the numeric provider HTTP status when the provider rejected the exchange. HTTP status is kept out of metric labels.

```text
Support model fallback reason=http_rejection exchange=2 http_status=422
```

| Reason | Meaning |
| --- | --- |
| `http_rejection`, `transport_failure`, `timeout` | Non-200 response, connection or I/O failure, or exhausted time budget. |
| `unexpected_response_shape`, `unexpected_finish_reason`, `output_token_limit`, `response_too_large` | Invalid protocol response, unsupported finish reason, a `length` finish, or response body above 32 KiB. |
| `tool_rejected`, `invalid_tool_metadata` | Rejected tool name, ID or arguments, or malformed or oversized signature metadata. |
| `tool_round_limit`, `tool_call_limit` | The provider requested another tool round or more calls than the request budget allowed. |
| `missing_grounding`, `answer_validation_failed` | The provider finished without the required classification tool or produced text outside the approved answer lines. |

The log carries no raw requests, replies, customer questions, tool results, credentials or signatures. The HTTP response continues to expose `response_mode`. Actuator exposure and endpoint authorization are unchanged.

## Qualification and limitations

The integration test provider is a controlled loopback HTTP server. It exercises the real JSON protocol, tool and ID checks, credentials-off path, grounding and answer validation, timeout and rate-limit fallback, concurrency admission, and application state changes. Live external-provider qualification requires valid provider API credentials and authorization to use them. A ChatGPT subscription does not supply API billing or credentials. [API quickstart](https://developers.openai.com/api/docs/quickstart)

The Phase 8 baseline focused run passed 2 policy tests and 22 HTTP integration cases. In the successful model exchange, the mock requested four functions and received their scoped tool results before composing an answer. The timeout case stalled after response headers and still returned fallback. The concurrent case held one model call open while a second support request and a legitimate order update completed.

The Phase 8 baseline `.\mvnw.cmd -o -B -ntp verify` run passed **124 tests**, including 18 unit tests and 106 integration tests, with zero failures, errors or skips. It took 4 minutes 41 seconds. The existing concurrent tracking regression delivered 72 of 72 updates across 24 streams with zero errors and zero remaining connections. Its 95th-percentile update latency was 1,026 ms in that run.

The packaged application built and started in a uniquely named Compose project with no AI credentials. Readiness and liveness were `UP`, Swagger loaded, and OpenAPI included the support operation. Authenticated fallback answered an unpaid order, then matched the ETA on the existing authorized SSE endpoint after dispatch and offer acceptance. Pausing the isolated Redis returned `TRACKING_UNAVAILABLE` with null presence and ETA while preserving order status and assignment. Liveness remained `UP`. Redis recovery restored the ETA. Order GET, delivery support and the terminal SSE event all agreed, and the curl stream ended normally. The disposable containers and volume were removed afterward.

Phase 8.1 focused qualification passed **35 tests** (2 unit and 33 integration). The loopback provider accepted two tool-call rounds with three exact signatures attached to the proper IDs and an unsigned call alongside them. The mock returned HTTP 400 for missing, edited and swapped signatures. Separate cases exercised malformed and oversized metadata, an unsigned tool flow, and HTTP 422 on exchange 2. The log assertion verified that the reason, exchange and status were present while provider text, the customer question, credentials and signatures were absent. These tests did not use live inference.

The complete Phase 8.1 `.\mvnw.cmd -o -B -ntp verify` run passed **135 tests** (18 unit and 117 integration) with zero failures, errors or skips in 5 minutes 14 seconds. The concurrent tracking regression delivered 72 of 72 updates across 24 streams with zero errors and zero remaining connections. Its local p95 was 1,016 ms.

Live Gemini qualification of the patched app remains pending. The automated runs used a loopback mock and disposable PostgreSQL and Redis. The existing `tomato-phase8-c023769d` project on port `62332` remained available for manual testing. [App-only rebuild and live requalification](phase-8-postman.md#6-repeat-live-qualification-in-the-existing-phase-8-project)

Exact line validation limits stylistic variation and open-ended support. It constrains materially contradictory model text and leaves meaning dependent on the accuracy and freshness of the underlying evidence. The current endpoint uses English answer lines. A live provider's policy, model behavior, and performance require separate qualification. Per-customer rate limiting remains outside this phase.

## Changed files

| Files | Purpose |
| --- | --- |
| `src/main/java/com/tomato/live/support/SupportController.java`, `SupportResponse.java` | HTTP contract, validation, authorization and OpenAPI. |
| `support/SupportRepository.java`, `SupportTools.java` | Customer-scoped evidence and bounded, memoized tool functions. |
| `support/DelayClassification.java`, `SupportAnswers.java` | Explicit classification and evidence-backed response validation and fallback. |
| `support/SupportModel.java`, `SupportService.java` | Provider protocol, execution bounds, orchestration and metrics. |
| `src/main/java/com/tomato/live/tracking/TrackingProjection.java`, `TrackingSnapshots.java`, `TrackingSnapshot.java` | Share the existing tracking projection across SSE and support. |
| `src/main/resources/application.yml`, `compose.yaml`, `.env.example` | Optional provider controls and placeholders. |
| `src/test/java/com/tomato/live/support/SupportIT.java`, `MockSupportProvider.java`, `SupportPolicyTest.java` | Real database, Redis, HTTP protocol and deterministic policy tests. |
| `README.md`, `docs/phase-8-report.md`, `docs/phase-8-postman.md` | API reference, qualification and manual checks. |

Phase 8.1 edits are limited to `SupportModel.java` and `SupportService.java` for signature replay and diagnostics, `MockSupportProvider.java` and `SupportIT.java` for qualification, and the README and two Phase 8 guides. The existing provider defaults, API surface and persistence schema remain in place.

The changes are unstaged on baseline `53d9365`. Applied migrations are intact, and qualification used disposable services and local test credentials. The existing development stack and data were outside the test commands.

[Manual Postman and provider checks](phase-8-postman.md)

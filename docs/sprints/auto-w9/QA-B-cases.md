# Wave 9 QA-B test cases (written before execution)
Classes: core `W9QaBCoreApiTest` (backend, ApiTestBase); gateway `W9QaBWebhookTest` (services/comms-gateway); control-plane `W9QaBUsageFeedTest`.
Roles: owner = full grants; desk = reports:view only (no staff view); view-only = patients view, no edit.

## ADM-052 (/v1/reports/doctor-productivity)
- A1 desk/doctor caller (reports:view, no staff view) sees only own row; owner sees both doctors; no patient name or id in body.
- A2 tenant B owner sees none of tenant A's doctors (RLS on doctor_daily_metrics).
- A3 boundary: consult rows with scheduled=0 -> utilisation null; consult minutes=0 -> avg and revenue/hour null (not 0, no 500).
- A4 boundary: consult minutes > scheduled minutes -> utilisation reported honestly (>100), no overflow.
- A5 range maths: 2 scheduled days, consult on 1 -> utilisation = consult min / scheduled min of the whole period (spec AC3).
- A6 permission absent: no reports:view -> 403; no token -> 401. Rollup job re-run (recomputeFlow twice) gives identical row (idempotent).
## COM-041 desk tasks
- B1 role without patients:edit: GET and POST done -> 403, task stays open.
- B2 unknown uuid -> 404; malformed id -> 400 (never 500).
- B3 cross-tenant done -> 404 and task still open for its own clinic; list never shows other clinic rows.
- B4 double mark-done with same Idempotency-Key -> 204 + replay header, one audit row; second done without key -> record status (spec says idempotent).
- B5 audit details carry no patient name/phone.
## PLT-001 / PLT-026 targeted
- C1 refresh token as bearer -> 401; access token as refresh token -> 401; expired access token -> 401.
- C2 same Idempotency-Key from two clinics on the same path does not replay or collide across tenants.
- C3 same key + different body on desk-tasks done path -> 422 IDEMPOTENCY_KEY_REUSED.
## COM-015 gateway webhook (service tests, real Postgres RLS + Valkey stand-in)
- D1 signature: uppercase-hex signature, "sha256=" missing prefix, signature over a different body, empty body -> 401/400, nothing stored.
- D2 off by default: context without comms.meta.webhook.app-secret has no WhatsAppWebhookController bean (ApplicationContextRunner).
- D3 replay: same delivered status 3x -> one inbound_event, one status event; reordered read-before-delivered -> final read, pricing still applied once.
- D4 unknown message id: 200 ack, retried then ignored, no event; message id of tenant A cannot move tenant B row.
- D5 failed status with non-digit error code does not store it; oversized id (>128) ignored; non-whatsapp field ignored.
- D6 no PHI: stored body and captured logs do not contain recipient number or message text.
## COM-024 / control plane usage feed
- E1 gateway consumer reads both comms and organization streams (existing CommsConsumerTest re-run).
- E2 usage event with bad channel (CHECK violation) is dead-lettered, later good event still lands (no stream block).
- E3 negative count/cost event rejected; replay of same day overwrites, a different tenant's rows untouched (isolation).

# Comms Gateway runbook (COM-007)

`services/comms-gateway`: WhatsApp/SMS/email sending and the Meta webhook, with its own Postgres (roles `comms_migrator`, `comms_app`) and the Valkey consumer group `comms` on `ev:<region>:comms`. It calls Core only through `/internal/v1/**` (service token, `aud=internal`). Port 3809, health `/actuator/health/readiness` (db + streams). Board: Grafana "Comms Gateway". Alerts: `infra/observability/comms-gateway.rules.yml`.

Status of this document: written, not yet exercised in a game day (Needs external action: a prod-in cell and an on-call rota).

## Who does what when a dependency is down
| Down | What still works | Do |
|---|---|---|
| Core | Webhooks are persisted and acked by Comms (no call to Core on the ack path); the consumer keeps reading | Nothing to do in Comms. Inbound items are processed when Core returns; watch `CommsConsumerLagging` fall afterwards. |
| Comms | Core keeps working; notification requests wait in `ev:<region>:comms` (stream is persistent) | Restart/roll back the deployment; the backlog drains on its own (target: under 10 min). Check lag on the board. |
| Meta | Sends fail or time out; webhooks stop | See "Meta outage". |
| Valkey | Readiness goes down (`streams`), pods leave the load balancer; Core's outbox keeps the events | Restore Valkey; Core redrive (`docs/architecture/events.md` section 8) if entries were lost. |

## Meta outage
1. Confirm at Meta's status page and in `comms_send_total{outcome}` (a rise in `failed`/`timeout`). The `CommsSendSloFastBurn` page is the signal.
2. Do not restart pods: unsent requests stay in the stream/outbox and are retried; a restart changes nothing.
3. Tell the clinics' front desks (reminders are late; OTP falls back to the in-process sender in Core, COM-009).
4. When Meta recovers, watch the burn rate fall and consumer lag return to under 5 s. Messages past their `notAfter` are expired, not sent (COM-003 rules).

## Webhook secret rotation (Meta app secret)
1. Create the new value in the cell secret store (installation class, path `cell/<cell>/platform/meta-app-secret`, see `docs/runbooks/secret-rotation.md`); never paste it in chat or tickets.
2. In Meta's app dashboard set the new app secret; during the overlap Meta signs with one secret only, so do steps 1-3 inside one minute and accept that a few webhooks fail signature checks.
3. Restart the gateway pods one by one (secrets are read at start). Webhook signature failures return to 0 on the board.
4. Meta retries failed webhooks for 7 days; nothing is lost. Record the rotation in the change log.
The webhook signature verification itself is built by the webhook story; until it lands this step only rehearses the secret store part.

## Replay dead letters
1. `CommsDeadLetter` pages with the entry in `ev:<region>:dlq` (`consumer=comms`; fields: `eventId`, `entryId`, `attempts`, `lastError` = exception class only).
2. Find the cause in the logs by `eventId` (no PHI is logged), fix or roll back.
3. Replay: Core's `RelayRedriveCommand`/`DlqReplayCommand` pattern (events.md section 8); the consumer is idempotent on the CloudEvents id, so a replay of an applied event is a no-op.

## Database roles
`comms_migrator` runs Flyway (`services/comms-gateway/src/main/resources/db/migration`) in the migrate job only; `comms_app` serves, DML only, `statement_timeout 5s`, no connect to the Core database. CI proves it (`CommsGrantTest`). Passwords come from the secret store.

## Scheduled sends and the inbox (COM-023, COM-030)
- Scheduler: needs `comms.core.base-url` (claim check). One leader per region (ShedLock `comms-send-scheduler`), 15 s tick. A due send past `notAfter` becomes `expired`, a claim-check 410 or 404 becomes `cancelled`; both publish `comms.message.status_changed.v1`. If Core is down the sends stay `scheduled`, are retried, and expire once their window passes. Alert `CommsReminderWindowMissBurn` (expired share above 1%) means Core or Valkey was unavailable for a while or the tick stopped: check `comms_scheduled_total{outcome}` and the lock row `shedlock.name = 'comms-send-scheduler'`.
- The Valkey due index is rebuilt from the database at start and every 20 ticks; losing Valkey costs nothing (the tick falls back to the partial index on `outbound_messages`).
- Inbox: only active when `comms.field-key` (base64, 32 bytes, from the secret store) is set; `/internal/v1/inbox/**` additionally needs `comms.internal-token`. Message text and phone numbers are encrypted at rest; rotating the field key needs a re-encryption job (not built).

## SMS channel (COM-026)
- On only where `comms.sms.bsp.url` (BSP base URL) and `comms.field-key` are set; `comms.sms.bsp.api-key` (secret store) authenticates to the BSP, `comms.sms.provider` (default `bsp`) names the webhook path. India only: any other `comms.region` refuses every send with 422 `SMS_DISABLED_FOR_REGION` (GCC sender registration is out of scope, T-309).
- Templates: `sms_templates` holds the DLT entity id, header (sender id), DLT template id, category (`otp`, `service_implicit`, `service_explicit`, `promotional`) and the exact registered body with `{#var#}` (1-30 characters each). Load rows from the DLT portal export; `tenant_id` NULL = the Nabd-shared registration (OTP / transactional), a clinic row = its own registration (promotional must be a clinic row). Set `status = 'suspended'` to stop a template. A text that matches no active template is refused locally with 422 `DLT_TEMPLATE_MISMATCH` and never reaches the BSP.
- Send: `POST /internal/v1/sms/messages` (`X-Internal-Token`, `X-Tenant-Id`, body `{to, text, patientRef?, requestId?}`) -> 202 `{messageId, status}` (`sent`, `failed`, `blocked` by the consent gate). No retry lane: a failed OTP is re-requested by the caller.
- Delivery reports: `POST /v1/webhooks/sms/{provider}`, HMAC-SHA256 of the body with `comms.sms.webhook.secret` in `X-Signature: sha256=<hex>`; for a BSP that cannot sign, set `comms.sms.webhook.allowed-ips` (comma-separated exact IPs) and it sends the secret in `X-Webhook-Secret`. With an allow-list set, every report must come from it. Anything else is 401 `BAD_SIGNATURE` (counter `comms.sms.webhook.rejected`). Reports are stored in `inbound_events` (`field = 'sms_dlr'`) and acked; a 2 s job applies them to `outbound_messages` and publishes `comms.message.status_changed.v1` (channel `sms`). A report for a message the gateway does not know yet stays pending for 10 passes, then `ignored`.
- Secret rotation: same steps as the Meta app secret above, with the BSP's console instead of Meta's.

## SMS fallback (COM-027)
- On wherever the SMS channel is on (same properties). A 5 s job (`comms.sms.fallback-tick-ms`) picks WhatsApp messages of every tenant that did not arrive and sends them once by SMS, linked by `fallback_of` and under the same `request_id`:
  - OTP lane: no `delivered` 30 s after it was sent (or queued). Other lanes: `failed`, or no delivery within 5 min. BULK never falls back. Messages older than 1 h are history and are skipped.
  - The SMS is the active, non-promotional `sms_templates` row whose `key` equals the WhatsApp `template_name` (the message's language first, then English), filled with the WhatsApp parameters in order; when a parameter is a secure link (`https://...`) the SMS carries the link only. No such template = no fallback (counter `comms.sms.fallback{outcome="no_sms_template"}`). Ops registers the DLT template with that key.
  - Meta error 131026 (not on WhatsApp) marks the number in `channel_reachability` (by phone hash, for every clinic). Its next due message goes by SMS at once and the WhatsApp row is cancelled (`error_code = 'sent-by-sms'`). The mark is trusted for 30 days.
  - One SMS per message: `fallback_of` is unique and checked before the BSP call, and the original gets `fallback_decided_at` so it is never looked at again. A queued WhatsApp copy is cancelled once its SMS went out.
- Desk: `POST /internal/v1/inbox/messages/{id}/sms` (`X-Internal-Token`, `X-Tenant-Id`, `X-Staff-Id`; Core checks `inbox:reply`) on a `failed` or `expired` inbox message -> 201 `{messageId, status}` (`sent`, `failed`, `blocked` = no consent). 404 `MESSAGE_NOT_FOUND`, 409 `MESSAGE_NOT_FAILED` / `ALREADY_SENT_BY_SMS`, 422 `NO_SMS_TEMPLATE` / `DLT_TEMPLATE_MISMATCH` / `SMS_DISABLED_FOR_REGION`. Audited in `inbox_audit` (`send_as_sms`).
- Metrics: `comms.sms.fallback{outcome}` (`sms_sent`, `sms_failed`, `sms_blocked`, `desk_*`, `already_sent`, `expired`, `marked_not_on_whatsapp`, `tick_error`, refusal codes).

## SMS STOP and DND (COM-028)
- Inbound SMS (MO): `POST /v1/webhooks/sms/{provider}/inbound`, same signature / allow-list rules as the delivery reports, body `{id, from, text}` or an array. Stored in `inbound_events` (`field = 'sms_mo'`, encrypted) and acked; a 2 s job (`comms.sms.mo-tick-ms`, needs `comms.core.base-url` + `comms.core.token`) relays texts of up to 64 characters to Core `POST /internal/v1/consents:sms-keyword`. Core's COM-002 matcher decides; a STOP withdraws `marketing` (never `messaging`): an all-clinics phone suppression plus the consent rows in the clinic of the latest SMS to the number (consent.changed.v1 updates the snapshot). The gateway marks the number opted out (`sms_numbers.marketing_opt_out_at`) and, for a new opt-out, sends one confirmation with the `optout_confirm` SMS template (clinic row first, else the shared row; load it from the DLT export, no variables, category `service_implicit`). No template = no confirmation (counter `comms.sms.mo{outcome="no_confirm_template"}`). Core down: rows go back to `pending` (`last_error_code = CORE_UNAVAILABLE`), `dead` after 100 attempts. START by SMS is not handled: re-subscribing is a desk action.
- Promotional SMS (template category `promotional`) are refused with status `blocked` and a `send_refusals` row when the number sent STOP (`OPTED_OUT`), is on the DND register (`DND`), or has no DND answer younger than `comms.sms.dnd.max-age` (default `PT24H`, to be confirmed by compliance against TRAI TCCCPR) and the BSP scrub (`POST {bsp}/dnd {to}` -> `{dnd}`) fails (`DND_CACHE_STALE`, fail closed). A promotional SMS also needs a patient with marketing consent. OTP and service SMS skip these checks. Counter `comms_send_refused_total{reason}`.

## Email channel (COM-029)
- On only where `comms.email.relay.url` (an HTTPS relay in the deployment's own region in front of SES or an SMTP relay; it takes `POST /email` `{reference, from:{name,address}, to, subject, html, text}` and answers `{id}`), `comms.email.from-address` (on the Nabd sending domain) and `comms.field-key` are set. `comms.email.relay.api-key` is the relay's bearer token. Addresses are encrypted at rest; mail carries a short notice and a secure link, never an attachment or the document.
- DNS (ops, per region, external): SPF, DKIM and DMARC (`p=quarantine`) records for the sending domain; check with test mail before enabling. Not verifiable from this repo.
- Send: `POST /internal/v1/email/messages` (`X-Internal-Token`, `X-Tenant-Id`) `{to, templateKey, language, params[<=5], fromName, patientRef?, requestId?, subjectIsMinor?}` -> 202 `{messageId, status}`. From shows as `<fromName> via Nabd`. A suppressed address answers `blocked` (error `ADDRESS_UNDELIVERABLE`); `patientRef` null (owner reports) skips the patient consent check.
- Templates: `email_templates` (`{{n}}` slots; `tenant_id` NULL = shared). `PUT /internal/v1/email/templates` saves a clinic's own and runs the PHI lint (`email_lint_rules`, a copy of the COM-014 deny words) on subject and body: 422 `EMAIL_TEMPLATE_PHI`. A row loaded by SQL is linted again at send.
- Bounces and complaints: SNS topic of the SES event destination -> `POST /v1/webhooks/email/ses`; the SNS signature is verified (certificate only from `https://sns.<region>.amazonaws.com`; `comms.email.sns.allowed-topics` pins the topic ARNs). Confirm the SNS subscription in the console (the handshake is acked, not followed). Reports are stored (`inbound_events`, `field = 'email_event'`) and acked; a 2 s job (`comms.email.event-tick-ms`) suppresses the address (`email_suppressions`: hash only), sets the message to `failed` (`HARD_BOUNCE` / `COMPLAINT`) and publishes `comms.message.status_changed.v1` (channel `email`). Soft bounces are ignored.
- Desk flag: `POST /internal/v1/email/suppressions:check` `{address}` -> `{undeliverable, reason?}`. Core calling it from the patient file is not built yet.

## Message usage and cost (COM-015)
- Pricing is captured once per message on `outbound_messages` (`pricing_category`, `currency`, `cost_micros` = millionths of the major unit, `cost_minor`, `priced_at`): an SMS when its delivery report is applied (the report's own `cost` in rupees wins, else the price list), a WhatsApp message from the `pricing` object of Meta's status webhook (`UsageService.priceFromMetaStatus`; `billable: false` = cost 0). The Meta status webhook receiver is not in this service yet (needs the Meta app, external), so until it is wired only SMS is priced in production.
- The price list is the table `message_prices` (region = `comms.region`, channel, pricing category, `valid_from`, currency, `price_micros`). Every seeded row is marked `needs_commercial_check`: replace them from the provider's current rate card with a new `valid_from` row (never edit history) and clear the flag once checked against an invoice. SMS rows are 0 until the BSP rate is known. A region with no row for a channel prices nothing: those messages stay unpriced and are not counted, so add the region's rows before sending there.
- Rollup: `comms.usage.rollup-cron` (default minute 20 of every hour) recomputes `message_usage_daily` for the last `comms.usage.lookback-days` (3) clinic-local days of every clinic with priced messages (UTC until the clinic's messaging settings have arrived) and publishes `comms.usage.reported.v1` once per clinic and closed day (id `usage:<tenant>:<day>`, `reported_at` set in the same transaction). Re-running is safe. After an outage longer than the look-back, start one instance with a larger `comms.usage.lookback-days`.
- Core reads `GET /internal/v1/usage?month=YYYY-MM` (`X-Internal-Token`, `X-Tenant-Id`) -> `{month, channels: [{channel, category, count, costMinor, currency}], whatsappCount}`; the month's cost is rounded once from the exact sum. 400 `INVALID_MONTH`, 401 without the token.

## Clinic's own WhatsApp number (COM-017)
Embedded signup, the per-clinic token vault, rotation and recovery: `comms-sender-token-rotation.md`. A new clinic sends from the shared sender until its own number is `active`. Core refuses to boot in the `prod` profile with the logging WABA stub (`WabaGatewayGuard`).

## Rollout order: reminder quick-reply buttons (COM-043)
Core appends the 32-hex appointment ref to a reminder only for remote-cutover tenants, and only the new `comms-gateway` strips it. So:
1. Deploy `comms-gateway` **before** Core.
2. Keep `comms.button-key` **unset** until Meta has re-approved the 3-button reminder templates; with a key set before approval Meta rejects every reminder.
3. Edge (`patient-access-edge`) and `comms-gateway` must share the same button key.
4. Gateway secrets (FIN-019/020): `<secret_ref>` is a per-attempt name (`gateway-<provider>-<uuid>`); the external webhook-secret writer must read `secret_ref` from the account row and store `<secret_ref>-webhook`. Disconnect deletes both.

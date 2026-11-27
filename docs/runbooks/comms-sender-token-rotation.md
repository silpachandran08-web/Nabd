# Clinic WhatsApp sender: token rotation and recovery (COM-017)

Each clinic that connected its own number through embedded signup has one `TENANT` row in `sender_accounts` (Comms Gateway). Its Meta access token and registration PIN are sealed (AES-256-GCM) in `sender_secrets`; the row only holds the reference (`comms/sender/<id>/token`, `/pin`). Neither value is in `sender_accounts`, an API response, an event, the audit log or a log line. Never paste one in chat or a ticket.

## What is built and what is not
- Built: `SenderOnboardingService.rotateToken(senderId, newToken)` overwrites the sealed value in place (the old one is not kept) and stamps `rotated_at`.
- Not built: an operator endpoint or job that calls it, and a cloud secret manager behind `SenderTokenVault` (a sealed table is the shortcut). Until they exist rotation is an engineer-run step in the Comms Gateway application, never a SQL update by hand.

## When to rotate
1. A clinic reports its number "not sending" and `comms_send_total{outcome="failed"}` shows auth errors for one sender (Meta 190 family: token expired or revoked).
2. The clinic owner changed their Meta Business password or removed Nabd's access.
3. A suspected leak of the sealed table or of the key `comms.secret-key`.

## Per-clinic token (steps)
1. Confirm in the board that the failures are one sender, not Meta (see "Meta outage" in `comms-gateway.md`). Meanwhile the clinic is not stuck: send selection falls back to the shared sender while the own number is not `active`.
2. Cleanest path today: the owner reconnects. An engineer sets the old row `disabled` (the unique index `uq_sender_one_tenant_number` ignores disabled rows), the owner opens Integrations and connects again; the card allows it once the old row is disabled. The new row gets a fresh token.
3. If the number must stay on the same row: an engineer calls `rotateToken` with the new token obtained from the owner's Meta Business system user, in the Comms Gateway application context, then watches the next `verifying`/`active` poll.
4. Record who did it and when in the change log (no value).

## Platform key `comms.secret-key` (seals every token)
1. Put the new key in the cell secret store (installation class, see `secret-rotation.md`).
2. Re-seal every `sender_secrets` row with the new key in one maintenance step, then restart the pods one by one. There is no dual-key window: do not start pods with the new key before the re-seal finishes.
3. Verify with one clinic's next send. Old key is destroyed after the 24 h backup window.

## Meta app secret
Covered in `comms-gateway.md` ("Webhook secret rotation"). It is the platform's app secret, used in the code exchange and webhook signatures; it is not per clinic.

## Recovery of a half-finished signup
A row stuck in `pending` with an `onboarding_step` is retried by the onboarding job (transient Meta errors). A `META_CODE_INVALID` code is single use and expires in minutes: the owner starts again from the Integrations card. A `restricted` row is a Meta decision (display name or quality); Nabd support handles it with Meta, the clinic keeps using the shared number meanwhile.

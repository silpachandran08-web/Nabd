# ABDM HIU: pulling a patient's outside records (IDC-059)

Status: built and tested against a stand-in for the gateway and the HIP. Not yet run against the ABDM sandbox (M3 test sheet and submission are external, see "Open").
Switched on per clinic like every ABDM feature (`tenant_integrations_abdm.enabled`); a clinic with the switch off cannot raise a request and every callback for it is dropped.

## Flow
1. The treating doctor (a clinician with `clinical:edit`) calls `POST /v1/exchange/abdm/consent-requests` (Idempotency-Key required): patient, purpose, hiTypes, past date range, expiry. 409 `abdm-not-enabled` / `hfr-not-verified`, 422 `no-abha`, 403 `doctor-only`. The row is `QUEUED`; the gateway call goes out outside any DB transaction and the job retries it (backoff, 8 attempts, then `FAILED send-failed`).
2. Gateway callbacks (`/abdm/v3/hiu/...`, gateway-signed bearer, same check as the HIP callbacks): `consent/request/on-init` (consent request id, `REQUESTED`), `consent/request/notify` (`GRANTED` -> fetch the artefact; `DENIED`, `EXPIRED`, `REVOKED`), `consent/on-fetch` (the granted scope; it can only narrow what was asked; access mode must be VIEW; `FETCHED`), `health-information/on-request` (transaction id, `DATA_REQUESTED`). The clinic is found from the REQUEST-ID / consent request id / transaction id by `abdm_hiu_tenant_for` (ids only).
3. `POST /abdm/v3/hiu/health-information/transfer` is the data-push URL given to the HIPs (`app.abdm.hiu.data-push-url`). It is not gateway-signed: it is accepted only for a `DATA_REQUESTED` transaction id, once, and only if the Fidelius payload opens with the request's one-time Curve25519 key (sealed in `abdm_hiu_requests.hiu_private_key`, dropped when the data arrives) and its MD5 checksum matches. The decrypted bundle is parsed (`HiuBundleParser`: Patient/Organization/Practitioner/Provenance left out) into `abdm_hiu_records`.
4. `GET /v1/exchange/abdm/consent-requests[/{id}]` (status), `GET .../{id}/records` (the read-only panel, every item `source: "ABDM"`; `@PhiRead`; each read is an `exchange.abdm.hiu_viewed` audit row). Nothing can be written back or imported (STORE mode is IDC-051).

## Erasure
Copies live until `erase_at` = the consent's `dataEraseAt`, capped by `app.exchange.abdm.hiu.view-retention` (default PT24H). The job deletes due rows every 30 s (and the viewer already hides them); a `REVOKED` notification deletes them at once. Expiry and erasure run even when the ABDM switch is off.

## Open (needs the NHA / a decision)
- DEP-05: sandbox gateway paths (`app.abdm.hiu.*`), the public data-push URL, the M3 HIU test sheet and the submission. Not done here.
- Interop vectors for Fidelius (shared with IDC-058): the HIU side reuses `FideliusCrypto.decrypt` and has only the round-trip test.
- One artefact per request (the first); a patient who grants per facility yields more; a paged push (`pageCount` > 1) is refused (`invalid-payload`).
- The consent is not mirrored into the consent plane (the spec's `external_ref` mirror): the HIU tables are the record. The Outside-records panel of IDC-045 reads the consent plane and does not list these items; the staff-web option ("Via ABDM") is not built (no Record requests screen exists yet).
- The requester's HPR id is not sent (name only); permission `exchange:request` does not exist: `clinical:edit` / `clinical:view` are used.

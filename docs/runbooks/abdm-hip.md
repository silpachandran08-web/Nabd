# ABDM HIP: answering health-information requests (IDC-058)

Status: built and tested against stand-ins for the gateway and the HIU. Not yet run against the ABDM sandbox (M2 test sheet: external, see "Open").

## Flow
1. HIE-CM calls `POST /abdm/v3/hip/consent/notify` (gateway-signed bearer, `X-HIP-ID`, `REQUEST-ID`). GRANTED: the consent is mirrored into the consent plane (`source = ABDM`, `external_ref` = consentId) as PATIENT_APPROVED; the patient's ABDM approval is the patient step. REVOKED / EXPIRED: the mirror is closed in the same call and every open request for it ends (`consent-ended`).
2. HIE-CM calls `POST /abdm/v3/hip/health-information/request`. The request is checked, recorded in `abdm_hi_requests` as AWAITING_REVIEW and acknowledged. Nothing is built or sent yet.
3. Review (`GET/POST /v1/exchange/abdm/hi-requests`): the treating doctor (a clinician) releases or denies. After the escalation point the privacy officer (`compliance:approve`) may as well. After the review window the request is TIMED_OUT and the HIU is told it failed: it is never released without a person.
4. Release approves (doctor capacity) and activates the artefact if it is not active yet, then the custodian adapter (IDC-044) builds one bundle per care context from the artefact, Fidelius encrypts it and it is POSTed to the HIU's data-push URL. The gateway is then told TRANSFERRED or FAILED. Retries with backoff until the HIU's key expires or 8 attempts.

## Checks (all made at intake, at release and at every push attempt; any failure refuses, nothing is widened)
- consent status is PATIENT_APPROVED, DOCTOR_APPROVED or ACTIVE; neither the mirror's validity (capped at 180 days, narrower than ABDM's) nor ABDM's own expiry has passed;
- the requested data range lies wholly inside the granted range (no clamping, no intersection);
- only hiTypes with an exact category are served: Prescription, DiagnosticReport, OPConsultation, WellnessRecord, HealthDocumentRecord. DischargeSummary and ImmunizationRecord are dropped at mirror time (a consent with only those is not mirrored). No sensitivity label is ever granted by an ABDM consent;
- the consent must list care contexts (read as encounter ids); one without them, or with none readable, is not mirrored ("everything" is never assumed); at most 50;
- the HIU key is Curve25519 and unexpired, the nonce 32 bytes, the push URL https on the standard port to a public host;
- the consent is only visible to the clinic it was mirrored for (consent plane row policy).

## Open (needs the NHA / a decision)
- DEP-05: sandbox gateway paths (`app.abdm.hip.*`), M2 HIP test sheet run and the submission. Not done here.
- NHA query: is a HIP-side doctor review of a consented HI request acceptable inside the HIP response time? What is the response limit exactly? Until answered `app.exchange.abdm.review-sla` (default 15 minutes) and `escalate-after` (default 5 minutes) are placeholders, not NHA figures. Fallback named in the story: auto-release with post-hoc review for ABDM requests only: NOT built, it would need a product and compliance decision.
- Fidelius: written from the published algorithm (X25519, nonces XORed, HKDF-SHA256 salt = first 20 bytes, AES-256-GCM IV = last 12 bytes), key sent raw 32 bytes; the `checksum` field is MD5 of the plaintext. All three need the NHA interop vectors before go-live.
- ABDM's consent "expiry" is read from `permission.dataEraseAt`; confirm.
- Care contexts are read as encounter ids: this holds once IDC-057 (care-context linking) defines the reference it sends.
- No staff notification of an escalation beyond the review list and the audit log (no WhatsApp/e-mail to the privacy officer yet).

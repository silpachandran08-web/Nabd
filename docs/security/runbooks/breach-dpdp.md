# Runbook: personal data breach, DPDP Board and affected parties (72 hours)

Story PLT-051 (T-240, T-358). Owner: Nabd Compliance Ops (the DPO). Clinics only confirm facts; Nabd runs the process (FRD DPO-03).
Console: platform console, Incident cases (`/platform/incidents`). API: `/v1/platform/incidents`. Wording of the regulator forms and the patient
notice is **pending counsel sign-off**; this runbook fixes the steps, owners and clocks, not the legal text.

## Clocks
| Clock | Starts | Due | Where it shows |
|---|---|---|---|
| CERT-In report (see `cert-in-6h.md`) | detection (`detected_at`) | detected + 6 h | red chip from 75% elapsed (4 h 30 min), overdue after due |
| Data Protection Board and affected parties (DPDP) | detection | detected + 72 h | red chip from 54 h |
Detection is when anyone at Nabd first had reason to believe a breach happened (an alert, a clinic call, a researcher mail), not when the case is opened.
Enter the real detection time in the case. KSA / UAE / Qatar clocks are not wired: a case in those regions shows "No regulator clock for this market yet"
and the DPO follows the local rule by hand until that market's cell arrives (DECISIONS_PENDING).

## Steps
1. **Open the case** (DPO or super admin, `incidents:manage`). An audit-chain verification failure opens a case by itself and pages the DPO within 5 minutes
   (see `dpo-paging.md`). Set severity, category, the affected clinics (all in one region) and an estimate of records. **No patient names, phone numbers,
   ABHA or Aadhaar numbers in the summary or notes**: the server redacts obvious patterns, but do not rely on it.
2. **Contain.** Engineering stops the cause (revoke access, rotate keys, disable the integration). Add a note per action; press "Mark contained".
3. **Establish facts with the clinic owner.** Send the clinic owner notice (template `clinic_owner_incident_notice` v1, email) from the console. The owner confirms
   facts only (what data, which dates, who had access); they do not file anything.
4. **File with the regulators** inside the clocks (CERT-In: `cert-in-6h.md`; Board: the Board's prescribed intimation, then the detailed report within 72 h).
   After filing, log it in the case with the matching template (`cert_in_report`, `dpdp_board_notice`). Logging stops that clock and moves the case to *notified*.
   The platform does not transmit regulator forms; the DPO files them and the log is the evidence.
5. **Tell affected patients** (DPDP: each affected Data Principal) through the clinic, using the counsel-approved notice. Log it (`patient_incident_notice`, channel
   whatsapp / email / letter). Logged only; nothing is sent by the platform.
6. **Close** (DPO only): root cause and corrective actions. A closed case takes no further notes or notifications.

## Evidence the DPO keeps
The case timeline (opened, contained, every notification with time, channel and template version), the audit log entries `platform_incident.*`, the filed regulator
acknowledgements (stored outside the case, in the security pack), and the game-day findings (`game-day.md`).

## Do not
Do not wait for certainty before opening a case (clocks run from suspicion). Do not paste PHI into any field. Do not close a case with a clock still *overdue* without a note saying why.

# Runbook: paging the DPO from privacy alerts

Story PLT-051 (T-240). Target: the DPO is paged within 5 minutes of a privacy alert, and a case is open with `detected_at` taken from the alert.

## What pages today
| Alert | Source | Case opened | Page |
|---|---|---|---|
| Audit chain verification failure | `shared.audit_chain.verify_failed.v1` (nightly verify, OPS-067) | automatically by `AuditChainFailureIntake` (category `audit_chain_verify_failed`, severity high, one open case per clinic) | `platform.incident.opened.v1` then `DpoPager` emails every active `compliance_dpo` operator, once per case |
| Operator opens a case by hand | console / API | on submit | same |
| Read-volume anomaly, support-access misuse | not wired: no alert event exists yet | the DPO or SRE opens the case by hand | same. When these alerts exist they call `IncidentService.openFromAlert` the same way as the chain check |

The page is an **email** to the DPO operators (no on-call tool is integrated: needs devops to choose one; then swap `IncidentMailer` for it). A DPO operator with no
email accepted is retried by the outbox with backoff and dead-letters visibly; with no active `compliance_dpo` operator the case still opens, the console shows
"DPO paged (0 of 0)" and an error is logged: keep at least two active DPO operators.

## DPO first 15 minutes
Open the case in the console, confirm the detection time, assign containment, start `breach-dpdp.md`. For India start `cert-in-6h.md` at once.
KSA / UAE: no equivalent clock is wired; follow the local regulator rule by hand and record each step as a note.

# ADHICS gap report (PLT-055), DRAFT for the compliance lead

Status: **open, not closed.** This is an engineering pre-assessment. The ADHICS control text is not in this repository, so control
IDs are not quoted and no control is marked "closed". The compliance lead / DPO must map each row to the official control list,
accept or reject the evidence, and approve exceptions before the first UAE tenant holds data (acceptance criterion 1).

Status values: `evidence` (repo evidence exists, awaiting compliance review), `gap` (nothing found), `open` (needs the compliance lead).

| Domain | Repo evidence | Status | Tracker / exception |
|---|---|---|---|
| Access control, roles, step-up | RBAC matrix, step-up on sensitive actions (nabd-dev section 4), IDC-029 access policy | evidence | stored-not-enforced IDC-029 rules (decision 199) |
| Audit and accountability | `AuditService`, audit chain and archive (OPS-068), PHI read log | evidence | none |
| Data classification and protection | `db/classification.yaml`, RLS on tenant tables, per-tenant data keys | evidence | none |
| Data residency, regions | region rules, `infra/regions`, UAE cell (EP38) | open | UAE cell not provisioned (Phase 4) |
| Retention and disposal | `retention_policies`, legal holds (PLT-049), AE 25-year seed (V5360) | evidence, AE unconfirmed | DECISIONS_PENDING: AE confirmation and emirate variations |
| Incident response, breach notification | runbooks under `docs/runbooks` | open | compliance lead to confirm UAE notification duties |
| Business continuity, backup | ADR 0016 hosting, devops-sre runbooks | open | UAE-region backup not yet defined |
| Third-party / supplier management | sub-processor list | open | UAE hosting provider not chosen |
| Personnel security, awareness | none in repository | gap | organisational, outside code |
| Network and endpoint security | hosting config | open | pen-test and UAE environment pending |

Remediation: each `open` or `gap` row becomes a tracker item (T-273) with an owner; an item that will not be closed needs a written
exception approved by the DPO. Nothing here is a statement of compliance.

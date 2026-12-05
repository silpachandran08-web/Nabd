SET lock_timeout = '5s';
-- IDC-022: resolving a correction request (DPDP s.12). A demographic correction is applied by the desk; a clinical one is routed to a
-- clinician who amends the note (existing amendment endpoint) or records why the original stands. The request keeps who it was routed
-- to, how it ended and the confirmation that closed it (single use). escalated_at dedupes the overdue escalation to the owner.
ALTER TABLE dsr_requests
  ADD COLUMN IF NOT EXISTS correction_scope    text CHECK (correction_scope IN ('demographic', 'clinical')),
  ADD COLUMN IF NOT EXISTS routed_to           uuid,
  ADD COLUMN IF NOT EXISTS routed_at           timestamptz,
  ADD COLUMN IF NOT EXISTS closure_outcome     text CHECK (closure_outcome IN ('applied', 'amended', 'refused')),
  ADD COLUMN IF NOT EXISTS decision_step_up_id uuid,
  ADD COLUMN IF NOT EXISTS decided_by          uuid,
  ADD COLUMN IF NOT EXISTS escalated_at        timestamptz;
-- migration-lint: allow MIG-001 partial index on the few decided corrections; CONCURRENTLY cannot run in the Flyway transaction
CREATE UNIQUE INDEX IF NOT EXISTS uq_dsr_requests_decision_step_up ON dsr_requests (decision_step_up_id) WHERE decision_step_up_id IS NOT NULL;

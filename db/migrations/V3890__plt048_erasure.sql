SET lock_timeout = '5s';
-- PLT-048: erasure requests are executed as a saga. Re-runnable: every statement is IF NOT EXISTS / OR REPLACE / ON CONFLICT.
--
-- The request keeps its own approval and notice: the owner approves (step-up, recorded), the execution time is approval + 48 h
-- (a CHECK, not only code), and nothing runs before it. A request moves received -> awaiting_notice -> in_progress -> completed.

ALTER TABLE dsr_requests
  ADD COLUMN IF NOT EXISTS erasure_approved_at        timestamptz,
  ADD COLUMN IF NOT EXISTS erasure_approved_by        uuid,
  ADD COLUMN IF NOT EXISTS erasure_note               text CHECK (char_length(erasure_note) <= 500),
  ADD COLUMN IF NOT EXISTS erasure_execute_at         timestamptz,
  ADD COLUMN IF NOT EXISTS erasure_notice_at          timestamptz,
  ADD COLUMN IF NOT EXISTS erasure_step_up_id         uuid,
  ADD COLUMN IF NOT EXISTS erasure_blocked_reason     text,
  ADD COLUMN IF NOT EXISTS erasure_hold_notified_at   timestamptz;
-- migration-lint: allow MIG-001 partial index on the few approved erasures; CONCURRENTLY cannot run in the Flyway transaction
CREATE UNIQUE INDEX IF NOT EXISTS uq_dsr_requests_erasure_step_up ON dsr_requests (erasure_step_up_id) WHERE erasure_step_up_id IS NOT NULL;
ALTER TABLE dsr_requests DROP CONSTRAINT IF EXISTS dsr_requests_erasure_notice_48h;
ALTER TABLE dsr_requests ADD CONSTRAINT dsr_requests_erasure_notice_48h
  CHECK (erasure_execute_at IS NULL OR (erasure_approved_at IS NOT NULL AND erasure_notice_at IS NOT NULL AND erasure_execute_at >= erasure_approved_at + interval '48 hours')) NOT VALID;
ALTER TABLE dsr_requests VALIDATE CONSTRAINT dsr_requests_erasure_notice_48h;

-- An erased patient keeps the row (retained records point at it) with its identity removed. status 'erased' takes the row out of every
-- search and list that reads active patients; pseudonymous_ref replaces the name everywhere a name is shown (audit and read-log views).
ALTER TABLE patients
  ADD COLUMN IF NOT EXISTS erased_at         timestamptz,
  ADD COLUMN IF NOT EXISTS restricted        boolean NOT NULL DEFAULT false,
  ADD COLUMN IF NOT EXISTS pseudonymous_ref  text;
ALTER TABLE patients DROP CONSTRAINT IF EXISTS patients_status_check;
ALTER TABLE patients ADD CONSTRAINT patients_status_check CHECK (status IN ('active', 'merged', 'erased')) NOT VALID;
ALTER TABLE patients VALIDATE CONSTRAINT patients_status_check;

-- One row per (request, module): the saga's state. A step is 'done' only in the transaction that did its work.
CREATE TABLE IF NOT EXISTS erasure_steps (
  id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id  uuid NOT NULL REFERENCES tenants(id),
  request_id uuid NOT NULL REFERENCES dsr_requests(id),
  module     text NOT NULL,
  status     text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'done', 'failed')),
  attempts   int NOT NULL DEFAULT 0,
  last_error text,
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (request_id, module)
);
CREATE INDEX IF NOT EXISTS idx_erasure_steps_request ON erasure_steps (tenant_id, request_id);
SELECT enforce_tenant_rls('erasure_steps');

-- Sectoral retention per market and data class. Reference data (no tenant id), like dsr_market_periods.
-- NEEDS LEGAL CHECK: only the Indian clinical period (3 years, IMC Regulations as quoted in the PLT-048 spec) is filled in; a NULL
-- period is shown to the patient as "the period the law requires" until the DPO confirms the others.
CREATE TABLE IF NOT EXISTS erasure_retention_rules (
  region_code  char(2) NOT NULL REFERENCES regions(code),
  data_class   text NOT NULL CHECK (data_class IN ('clinical', 'tax', 'audit', 'consent')),
  retain_years int CHECK (retain_years > 0),
  basis        text NOT NULL,
  PRIMARY KEY (region_code, data_class)
);
INSERT INTO erasure_retention_rules (region_code, data_class, retain_years, basis)
SELECT r.code, c.data_class, NULL, 'NEEDS LEGAL CHECK: period not confirmed by the DPO'
  FROM regions r CROSS JOIN (VALUES ('clinical'), ('tax'), ('audit'), ('consent')) AS c(data_class)
ON CONFLICT DO NOTHING;
UPDATE erasure_retention_rules SET retain_years = 3, basis = 'IMC Regulations: medical records kept at least 3 years (PLT-048 spec)'
 WHERE region_code = 'IN' AND data_class = 'clinical' AND retain_years IS NULL;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    REVOKE ALL ON erasure_retention_rules FROM nabd_app;
    GRANT SELECT ON erasure_retention_rules TO nabd_app;
  END IF;
END $$;

-- Legal holds (PLT-049 owns placing and releasing them; the erasure engine only reads). Created here, with PLT-049's column shape, because
-- PLT-049 is not on this base yet; IF NOT EXISTS so whichever migration runs second does not fail.
CREATE TABLE IF NOT EXISTS legal_holds (
  id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id   uuid NOT NULL REFERENCES tenants(id),
  scope       text NOT NULL CHECK (scope IN ('patient', 'tenant', 'case')),
  patient_id  uuid,
  reason      text NOT NULL CHECK (char_length(reason) <= 500),
  placed_by   uuid NOT NULL,
  placed_at   timestamptz NOT NULL DEFAULT now(),
  released_by uuid,
  released_at timestamptz,
  CONSTRAINT legal_holds_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT legal_holds_patient_scope CHECK (scope <> 'patient' OR patient_id IS NOT NULL)
);
CREATE INDEX IF NOT EXISTS idx_legal_holds_open ON legal_holds (tenant_id, patient_id) WHERE released_at IS NULL;
SELECT enforce_tenant_rls('legal_holds');

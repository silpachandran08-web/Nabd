SET lock_timeout = '5s';
-- PLG-LIVE: which regions make a self-serve clinic wait for an operator to verify its registrations before controlled drugs
-- and the national health-exchange link are switched on. Region data, not a code switch.
ALTER TABLE regions ADD COLUMN IF NOT EXISTS operator_verification_required boolean NOT NULL DEFAULT false;
UPDATE regions SET operator_verification_required = true WHERE code = 'IN';

-- One row per owner submission: the step-up token's jti is the primary key, so one MFA confirmation submits once (a replay is a
-- unique violation) and a re-submission of the same registration still leaves its history.
CREATE TABLE master.tenant_verification_submissions (
  step_up_id      uuid PRIMARY KEY,
  verification_id uuid NOT NULL REFERENCES master.tenant_verifications(id),
  tenant_id       uuid NOT NULL REFERENCES tenants(id),
  submitted_by    uuid NOT NULL,
  created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_tenant_verification_submissions_v ON master.tenant_verification_submissions (verification_id);

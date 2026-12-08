SET lock_timeout = '5s';
-- CLN-028: a signed prescription of an ABHA-linked patient goes to ABDM as a PrescriptionRecord (care-context link, hiType Prescription). Expand-only, one new empty table.
-- One row per prescription (ABDM is the only target): the worker builds the bundle, checks it, links the care context outside any DB transaction and retries with backoff.
-- The bundle itself is not stored (it is PHI and is rebuilt from the signed record): bundle_sha256 is the hash of the bundle the link announced.
CREATE TABLE rx_exchange_submissions (
  id              uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id       uuid NOT NULL REFERENCES tenants(id),
  prescription_id uuid NOT NULL REFERENCES prescriptions(id),
  queue_entry_id  uuid NOT NULL,
  patient_id      uuid NOT NULL REFERENCES patients(id),
  care_context    uuid NOT NULL,
  status          text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','sending','sent','failed','dead','skipped')),
  bundle_sha256   text,
  external_ref    text,
  attempts        integer NOT NULL DEFAULT 0,
  last_error      text,
  next_attempt_at timestamptz NOT NULL DEFAULT now(),
  sent_at         timestamptz,
  created_at      timestamptz NOT NULL DEFAULT now(),
  updated_at      timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT rx_exchange_submissions_unique UNIQUE (tenant_id, prescription_id)
);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_rx_exchange_due ON rx_exchange_submissions (tenant_id, next_attempt_at) WHERE status IN ('pending','failed','sending');
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_rx_exchange_patient ON rx_exchange_submissions (tenant_id, patient_id);
SELECT enforce_tenant_rls('rx_exchange_submissions');
SELECT nabd_adopt_definer_functions();

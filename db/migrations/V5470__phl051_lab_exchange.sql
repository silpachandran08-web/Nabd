SET lock_timeout = '5s';
-- PHL-051: released lab reports shared with ABDM (care context) and GCC HIEs (HL7 v2 ORU^R01). Expand-only, three new empty tables.
-- hie_connections: which HL7 exchange a clinic is connected to (ABDM needs no row: it follows the clinic's verified HFR id and the patient's ABHA).
-- hie_opt_outs: the patient's choice not to be shared with any exchange (the spec's persons.hie_opt_out is not in the identity plane yet).
-- lab_exchange_submissions: one row per released report version and target; the worker sends it outside any DB transaction and retries with backoff.
CREATE TABLE hie_connections (
  tenant_id     uuid NOT NULL REFERENCES tenants(id),
  target        text NOT NULL CHECK (target IN ('nabidh','malaffi','ksa')),
  enabled       boolean NOT NULL DEFAULT true,
  facility_code text NOT NULL CHECK (length(facility_code) BETWEEN 1 AND 60),
  created_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, target)
);
SELECT enforce_tenant_rls('hie_connections');

CREATE TABLE hie_opt_outs (
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  patient_id   uuid NOT NULL REFERENCES patients(id),
  opted_out_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, patient_id)
);
SELECT enforce_tenant_rls('hie_opt_outs');

CREATE TABLE lab_exchange_submissions (
  id              uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id       uuid NOT NULL REFERENCES tenants(id),
  report_id       uuid NOT NULL REFERENCES lab_reports(id),
  patient_id      uuid NOT NULL REFERENCES patients(id),
  report_version  integer NOT NULL CHECK (report_version >= 1),
  target          text NOT NULL CHECK (target IN ('abdm','nabidh','malaffi','ksa')),
  status          text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','sending','sent','failed','dead','skipped')),
  external_ref    text,
  attempts        integer NOT NULL DEFAULT 0,
  last_error      text,
  next_attempt_at timestamptz NOT NULL DEFAULT now(),
  sent_at         timestamptz,
  created_at      timestamptz NOT NULL DEFAULT now(),
  updated_at      timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT lab_exchange_submissions_unique UNIQUE (tenant_id, report_id, target)
);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_lab_exchange_due ON lab_exchange_submissions (tenant_id, next_attempt_at) WHERE status IN ('pending','failed','sending');
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_lab_exchange_patient ON lab_exchange_submissions (tenant_id, patient_id);
SELECT enforce_tenant_rls('lab_exchange_submissions');
SELECT nabd_adopt_definer_functions();

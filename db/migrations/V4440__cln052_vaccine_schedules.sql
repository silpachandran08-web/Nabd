SET lock_timeout = '5s';
-- CLN-052: a child's vaccine calendar. vaccine_schedule_definitions / vaccine_schedule_versions are Nabd-defined regional reference
-- data (no tenant_id, no RLS, SELECT-only for nabd_app): schedule content is clinical and ships ONLY through the versioned import
-- (a later migration or import job, signed off by the CSO); this migration seeds NO rows, so no clinic sees a calendar until a
-- market's version is loaded and activated (see DECISIONS_PENDING, CLN-052). A version is live when activated_at <= now(); the
-- market's live version is the highest live one.
CREATE TABLE vaccine_schedule_versions (
  market       text NOT NULL CHECK (market IN ('IN', 'KSA', 'UAE')),
  version      int  NOT NULL CHECK (version > 0),
  activated_at timestamptz,
  PRIMARY KEY (market, version)
);
CREATE TABLE vaccine_schedule_definitions (
  market            text NOT NULL,
  version           int  NOT NULL,
  dose_code         text NOT NULL CHECK (dose_code ~ '^[A-Za-z0-9_.-]{1,40}$'),
  vaccine_name      text NOT NULL CHECK (btrim(vaccine_name) <> ''),
  programme         text NOT NULL CHECK (programme IN ('UIP', 'IAP', 'MOH', 'MOHAP')),
  min_age_days      int  NOT NULL CHECK (min_age_days >= 0),
  max_age_days      int  CHECK (max_age_days IS NULL OR max_age_days >= min_age_days),
  min_interval_days int  CHECK (min_interval_days IS NULL OR min_interval_days > 0),
  after_dose_code   text,
  optional          boolean NOT NULL DEFAULT false,
  PRIMARY KEY (market, version, dose_code),
  FOREIGN KEY (market, version) REFERENCES vaccine_schedule_versions (market, version),
  CHECK ((min_interval_days IS NULL) = (after_dose_code IS NULL))
);
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON vaccine_schedule_versions, vaccine_schedule_definitions FROM nabd_app;
    GRANT SELECT ON vaccine_schedule_versions, vaccine_schedule_definitions TO nabd_app;
  END IF;
END $$;

-- One row per child per dose, created and recomputed when the calendar is read or a dose is recorded. given/skipped rows are
-- never recomputed. reminded_at / visit_id: the one reminder that went to the guardian (and the booked visit it was combined with).
CREATE TABLE child_vaccine_doses (
  tenant_id         uuid NOT NULL REFERENCES tenants (id),
  patient_id        uuid NOT NULL,
  dose_code         text NOT NULL,
  schedule_version  int  NOT NULL,
  due_on            date NOT NULL,
  status            text NOT NULL CHECK (status IN ('due', 'overdue', 'given', 'skipped')),
  vaccine_record_id uuid,
  given_on          date,
  skip_reason       text CHECK (skip_reason IS NULL OR length(btrim(skip_reason)) BETWEEN 1 AND 500),
  skipped_by        uuid,
  reminded_at       timestamptz,
  created_at        timestamptz NOT NULL DEFAULT now(),
  updated_at        timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, patient_id, dose_code),
  CONSTRAINT child_vaccine_doses_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CHECK ((status = 'given') = (vaccine_record_id IS NOT NULL)),
  CHECK ((status = 'skipped') = (skip_reason IS NOT NULL))
);
CREATE INDEX idx_child_vaccine_doses_open ON child_vaccine_doses (tenant_id, due_on) WHERE status IN ('due', 'overdue');
SELECT enforce_tenant_rls('child_vaccine_doses');

-- vaccine_records: link to the schedule dose, FORCE RLS, and the per-child index scoped by tenant.
ALTER TABLE vaccine_records ADD COLUMN IF NOT EXISTS schedule_dose_code text;
-- migration-lint: allow MIG-001 vaccine_records is small and new in this wave; CONCURRENTLY cannot run in the Flyway transaction
CREATE UNIQUE INDEX IF NOT EXISTS uq_vaccine_records_dose ON vaccine_records (tenant_id, patient_id, schedule_dose_code) WHERE schedule_dose_code IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_vaccine_records_tenant_patient ON vaccine_records (tenant_id, patient_id, administered_at DESC);
DROP INDEX IF EXISTS idx_vaccine_records_patient;
SELECT enforce_tenant_rls('vaccine_records');
SELECT nabd_adopt_definer_functions();

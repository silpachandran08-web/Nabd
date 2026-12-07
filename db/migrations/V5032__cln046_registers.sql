SET lock_timeout = '5s';
-- CLN-046: chronic disease registers. register_definitions holds the Nabd defaults (tenant_id NULL, read-only to the app, 'read'
-- arm of enforce_tenant_rls) and a clinic's override (tenant_id set, base_id = the default it overrides; the API id of a register
-- is always the default's id). NO CLINICAL VALUE IS SEEDED: targets are '{}' and review_days NULL until the clinic's CSO sets them
-- (PUT /v1/specialty/registers/{id}/config), so nothing is flagged and no review date is computed from a number nobody signed off.
-- The ICD-10 category ranges per register are a first cut that needs CSO review. targets shape (all keys optional):
--   {"bp": {"systolicMin","systolicMax","diastolicMin","diastolicMax"}, "glucose": {"fasting"|"random"|"post_prandial": {"min","max"}} (mg/dL),
--    "hba1c": {"min","max"} (%)}
CREATE TABLE register_definitions (
  id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id   uuid REFERENCES tenants (id),
  base_id     uuid REFERENCES register_definitions (id),
  condition   text NOT NULL CHECK (condition ~ '^[a-z_]{2,30}$'),
  name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 80),
  codes       text[] NOT NULL,
  measures    jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(measures) = 'array'),
  review_days integer CHECK (review_days BETWEEN 1 AND 730),
  targets     jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(targets) = 'object'),
  auto_enrol  boolean NOT NULL DEFAULT true,
  active      boolean NOT NULL DEFAULT true,
  updated_by  uuid,
  updated_at  timestamptz NOT NULL DEFAULT now(),
  CHECK ((tenant_id IS NULL) = (base_id IS NULL))
);
CREATE UNIQUE INDEX uq_register_definitions_default ON register_definitions (condition) WHERE tenant_id IS NULL;
CREATE UNIQUE INDEX uq_register_definitions_override ON register_definitions (tenant_id, base_id) WHERE tenant_id IS NOT NULL;
INSERT INTO register_definitions (condition, name, codes, measures) VALUES
  ('diabetes',     'Diabetes',     ARRAY['E10','E11','E12','E13','E14'], '["glucose","hba1c"]'),
  ('hypertension', 'Hypertension', ARRAY['I10','I11','I12','I13','I15'], '["bp"]'),
  ('asthma',       'Asthma',       ARRAY['J45','J46'],                   '[]'),
  ('thyroid',      'Thyroid',      ARRAY['E00','E01','E02','E03','E04','E05','E06','E07'], '[]');

-- seeded before RLS is forced: the insert policy only allows a clinic's own rows
SELECT enforce_tenant_rls('register_definitions', 'read');

CREATE TABLE register_enrolments (
  id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id           uuid NOT NULL REFERENCES tenants (id),
  patient_id          uuid NOT NULL,
  register_id         uuid NOT NULL REFERENCES register_definitions (id),
  source              text NOT NULL CHECK (source IN ('diagnosis', 'manual')),
  enrolled_by         uuid,
  enrolled_at         timestamptz NOT NULL DEFAULT now(),
  status              text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'left')),
  next_review_on      date,
  overdue_notified_at timestamptz,
  CONSTRAINT register_enrolments_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
-- one active enrolment per patient and register
CREATE UNIQUE INDEX uq_register_enrolments_active ON register_enrolments (tenant_id, register_id, patient_id) WHERE status = 'active';
CREATE INDEX idx_register_enrolments_review ON register_enrolments (tenant_id, register_id, next_review_on) WHERE status = 'active';
CREATE INDEX idx_register_enrolments_patient ON register_enrolments (tenant_id, patient_id) WHERE status = 'active';
SELECT enforce_tenant_rls('register_enrolments');

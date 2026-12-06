SET lock_timeout = '5s';
-- CLN-012: coded diagnoses per visit (title and list version are stored as recorded, so an old visit stays readable after a list
-- switch) and each doctor's starred codes. clinical_notes.diagnosis stays the human-readable summary generated from these rows.
CREATE TABLE visit_diagnoses (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  queue_entry_id uuid NOT NULL REFERENCES queue_entries(id),
  patient_id     uuid NOT NULL REFERENCES patients(id),
  code           text NOT NULL,
  list_version   text NOT NULL REFERENCES icd10_lists(list_version),
  title          text NOT NULL,
  is_primary     boolean NOT NULL DEFAULT false,
  qualifier      text,
  position       int NOT NULL,
  created_by     uuid NOT NULL REFERENCES staff(id),
  created_at     timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT visit_diagnoses_code_shape CHECK (code ~ '^[A-Z][0-9]{2}(\.[0-9A-Z]{1,4})?$') NOT VALID,
  CONSTRAINT visit_diagnoses_qualifier_len CHECK (qualifier IS NULL OR length(qualifier) <= 200) NOT VALID,
  CONSTRAINT visit_diagnoses_visit_code UNIQUE (tenant_id, queue_entry_id, code)
);
ALTER TABLE visit_diagnoses VALIDATE CONSTRAINT visit_diagnoses_code_shape;
ALTER TABLE visit_diagnoses VALIDATE CONSTRAINT visit_diagnoses_qualifier_len;
-- exactly one primary per visit (a visit with no rows has none)
CREATE UNIQUE INDEX uq_visit_diagnoses_primary ON visit_diagnoses (tenant_id, queue_entry_id) WHERE is_primary;
CREATE INDEX idx_visit_diagnoses_patient_code ON visit_diagnoses (tenant_id, patient_id, code);
SELECT enforce_tenant_rls('visit_diagnoses');

CREATE TABLE doctor_icd10_favourites (
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  doctor_id    uuid NOT NULL REFERENCES staff(id),
  code         text NOT NULL CHECK (code ~ '^[A-Z][0-9]{2}(\.[0-9A-Z]{1,4})?$'),
  uses         int NOT NULL DEFAULT 0,
  last_used_at timestamptz,
  PRIMARY KEY (tenant_id, doctor_id, code)
);
SELECT enforce_tenant_rls('doctor_icd10_favourites');
SELECT nabd_adopt_definer_functions();

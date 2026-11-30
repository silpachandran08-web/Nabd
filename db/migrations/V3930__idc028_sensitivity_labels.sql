SET lock_timeout = '5s';
-- IDC-028: sensitivity labels on clinical rows, computed on write by clinical.SensitivityLabeler (department specialty,
-- ICD-10 tokens in the diagnosis/condition text, the author's explicit mark) and by SensitivityBackfillJob for older rows.
-- The spec's patient_conditions is chronic_conditions here; lab_results is included (the story context names lab results).
-- RLS on these tables is unchanged. The adding default is constant, so each ADD COLUMN is metadata-only; the CHECK scans once.
ALTER TABLE clinical_notes ADD COLUMN IF NOT EXISTS sensitivity text[] NOT NULL DEFAULT '{}'
  CONSTRAINT clinical_notes_sensitivity_chk CHECK (sensitivity <@ ARRAY['mental_health', 'hiv_sti', 'reproductive', 'substance_use', 'genetic', 'sexual_violence']::text[]);
ALTER TABLE prescriptions ADD COLUMN IF NOT EXISTS sensitivity text[] NOT NULL DEFAULT '{}'
  CONSTRAINT prescriptions_sensitivity_chk CHECK (sensitivity <@ ARRAY['mental_health', 'hiv_sti', 'reproductive', 'substance_use', 'genetic', 'sexual_violence']::text[]);
ALTER TABLE chronic_conditions ADD COLUMN IF NOT EXISTS sensitivity text[] NOT NULL DEFAULT '{}'
  CONSTRAINT chronic_conditions_sensitivity_chk CHECK (sensitivity <@ ARRAY['mental_health', 'hiv_sti', 'reproductive', 'substance_use', 'genetic', 'sexual_violence']::text[]);
ALTER TABLE clinical_documents ADD COLUMN IF NOT EXISTS sensitivity text[] NOT NULL DEFAULT '{}'
  CONSTRAINT clinical_documents_sensitivity_chk CHECK (sensitivity <@ ARRAY['mental_health', 'hiv_sti', 'reproductive', 'substance_use', 'genetic', 'sexual_violence']::text[]);
ALTER TABLE patient_allergies ADD COLUMN IF NOT EXISTS sensitivity text[] NOT NULL DEFAULT '{}'
  CONSTRAINT patient_allergies_sensitivity_chk CHECK (sensitivity <@ ARRAY['mental_health', 'hiv_sti', 'reproductive', 'substance_use', 'genetic', 'sexual_violence']::text[]);
ALTER TABLE lab_results ADD COLUMN IF NOT EXISTS sensitivity text[] NOT NULL DEFAULT '{}'
  CONSTRAINT lab_results_sensitivity_chk CHECK (sensitivity <@ ARRAY['mental_health', 'hiv_sti', 'reproductive', 'substance_use', 'genetic', 'sexual_violence']::text[]);

-- Partial: every existing row has '{}' and is left out, so each index starts empty. btree_gin is installed by V1930.
-- migration-lint: allow MIG-001 CONCURRENTLY cannot run in the Flyway transaction; the partial index holds no existing row
CREATE INDEX IF NOT EXISTS idx_clinical_notes_sensitivity ON clinical_notes USING gin (tenant_id, sensitivity) WHERE cardinality(sensitivity) > 0;
CREATE INDEX IF NOT EXISTS idx_prescriptions_sensitivity ON prescriptions USING gin (tenant_id, sensitivity) WHERE cardinality(sensitivity) > 0;
CREATE INDEX IF NOT EXISTS idx_chronic_conditions_sensitivity ON chronic_conditions USING gin (tenant_id, sensitivity) WHERE cardinality(sensitivity) > 0;
CREATE INDEX IF NOT EXISTS idx_clinical_documents_sensitivity ON clinical_documents USING gin (tenant_id, sensitivity) WHERE cardinality(sensitivity) > 0;
CREATE INDEX IF NOT EXISTS idx_patient_allergies_sensitivity ON patient_allergies USING gin (tenant_id, sensitivity) WHERE cardinality(sensitivity) > 0;
CREATE INDEX IF NOT EXISTS idx_lab_results_sensitivity ON lab_results USING gin (tenant_id, sensitivity) WHERE cardinality(sensitivity) > 0;

-- A signed note, signed prescription or issued document stays final, except for its label: an update that changes nothing
-- but sensitivity (and the bookkeeping columns other triggers set) is let through, so a later label still reaches it.
CREATE OR REPLACE FUNCTION sensitivity_only_change(o jsonb, n jsonb) RETURNS boolean AS $$
  SELECT (o - 'sensitivity' - 'updated_at' - 'change_seq') = (n - 'sensitivity' - 'updated_at' - 'change_seq');
$$ LANGUAGE sql IMMUTABLE;

CREATE OR REPLACE FUNCTION clinical_notes_signed_is_final() RETURNS trigger AS $$
BEGIN
  IF OLD.status = 'signed' AND NOT sensitivity_only_change(to_jsonb(OLD), to_jsonb(NEW)) THEN
    RAISE EXCEPTION 'clinical note is signed and cannot be modified; add an amendment instead'
      USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION prescriptions_signed_is_final() RETURNS trigger AS $$
BEGIN
  IF OLD.status = 'signed' AND NOT sensitivity_only_change(to_jsonb(OLD), to_jsonb(NEW)) THEN
    RAISE EXCEPTION 'prescription is signed and cannot be modified'
      USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION clinical_documents_issued_is_final() RETURNS trigger AS $$
BEGIN
  IF OLD.status = 'issued' AND (TG_OP = 'DELETE' OR NOT sensitivity_only_change(to_jsonb(OLD), to_jsonb(NEW))) THEN
    RAISE EXCEPTION 'clinical document is issued and cannot be % (clinical_documents)', lower(TG_OP)
      USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  IF TG_OP = 'DELETE' THEN
    RETURN OLD;
  END IF;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- Checkpoint of SensitivityBackfillJob: one row per tenant and resource; last_id is the keyset cursor (ids are uuid).
CREATE TABLE IF NOT EXISTS sensitivity_backfill_progress (
  tenant_id   uuid        NOT NULL REFERENCES tenants (id),
  resource    text        NOT NULL CHECK (resource IN ('notes', 'prescriptions', 'conditions', 'documents', 'allergies', 'lab-results')),
  last_id     uuid,
  rows_done   bigint      NOT NULL DEFAULT 0,
  started_at  timestamptz NOT NULL DEFAULT now(),
  finished_at timestamptz,
  PRIMARY KEY (tenant_id, resource)
);
SELECT enforce_tenant_rls('sensitivity_backfill_progress');

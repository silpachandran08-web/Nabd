SET lock_timeout = '5s';
-- CLN-011: clinic-shared note templates, smart phrases and clinical settings (resolved doctor > clinic > Nabd default).
-- Expand-only and safe to re-run. A clinic-scope row has no doctor; a personal row always has one. No seeded clinical text.

ALTER TABLE note_templates ADD COLUMN IF NOT EXISTS scope text NOT NULL DEFAULT 'personal';
ALTER TABLE note_templates ADD COLUMN IF NOT EXISTS specialty_code text;
ALTER TABLE note_templates ADD COLUMN IF NOT EXISTS sections jsonb NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE note_templates ALTER COLUMN doctor_id DROP NOT NULL;
ALTER TABLE note_templates DROP CONSTRAINT IF EXISTS note_templates_scope;
ALTER TABLE note_templates ADD CONSTRAINT note_templates_scope
  CHECK (scope IN ('personal', 'clinic') AND (scope = 'personal') = (doctor_id IS NOT NULL)) NOT VALID;
ALTER TABLE note_templates VALIDATE CONSTRAINT note_templates_scope;
-- migration-lint: allow MIG-001 note_templates is a small per-clinic table (at most 100 rows per doctor); Flyway runs in a transaction
CREATE INDEX IF NOT EXISTS idx_note_templates_scope ON note_templates (tenant_id, scope, specialty_code);
SELECT enforce_tenant_rls('note_templates');

-- '.fev' style codes. A personal phrase overrides the clinic phrase with the same code; one row per (clinic, owner, code).
CREATE TABLE IF NOT EXISTS smart_phrases (
  id          uuid PRIMARY KEY,
  tenant_id   uuid NOT NULL REFERENCES tenants(id),
  doctor_id   uuid REFERENCES staff(id),
  scope       text NOT NULL CHECK (scope IN ('personal', 'clinic')),
  code        text NOT NULL CHECK (code ~ '^\.[a-z0-9]{2,12}$'),
  text        text NOT NULL CHECK (length(text) BETWEEN 1 AND 2000),
  updated_by  uuid NOT NULL REFERENCES staff(id),
  updated_at  timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT smart_phrases_owner CHECK ((scope = 'personal') = (doctor_id IS NOT NULL))
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_smart_phrases_code
  ON smart_phrases (tenant_id, coalesce(doctor_id, '00000000-0000-0000-0000-000000000000'::uuid), code);
SELECT enforce_tenant_rls('smart_phrases');

-- One clinic row (doctor_id NULL) and at most one row per doctor; settings holds only the fields set at that level.
CREATE TABLE IF NOT EXISTS clinical_settings (
  id          uuid PRIMARY KEY,
  tenant_id   uuid NOT NULL REFERENCES tenants(id),
  doctor_id   uuid REFERENCES staff(id),
  settings    jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(settings) = 'object'),
  updated_by  uuid NOT NULL REFERENCES staff(id),
  updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_clinical_settings_level
  ON clinical_settings (tenant_id, coalesce(doctor_id, '00000000-0000-0000-0000-000000000000'::uuid));
SELECT enforce_tenant_rls('clinical_settings');

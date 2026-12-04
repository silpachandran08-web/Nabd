SET lock_timeout = '5s';
-- ACC-014: slot types (sick / well / procedure ...) per clinic, assigned to a whole session or a minute range of it;
-- the visit type a booking was made for; per-doctor spoken languages and gender (gender filter stays off, DEC-27 / CEO-13).
-- Expand-only and safe to re-run.

CREATE TABLE IF NOT EXISTS slot_types (
  id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id  uuid NOT NULL REFERENCES tenants(id),
  code       text NOT NULL CHECK (code ~ '^[a-z0-9_]{1,30}$'),
  labels     jsonb NOT NULL DEFAULT '{}'::jsonb,
  colour     text CHECK (colour IS NULL OR colour ~ '^#[0-9a-fA-F]{6}$'),
  created_at timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT uq_slot_types_code UNIQUE (tenant_id, code)
);
SELECT enforce_tenant_rls('slot_types');

CREATE TABLE IF NOT EXISTS session_slot_type_rules (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id        uuid NOT NULL REFERENCES tenants(id),
  working_hours_id uuid NOT NULL REFERENCES doctor_working_hours(id) ON DELETE CASCADE,
  slot_type_id     uuid NOT NULL REFERENCES slot_types(id),
  from_minute      int CHECK (from_minute BETWEEN 0 AND 1439),
  to_minute        int CHECK (to_minute BETWEEN 1 AND 1440),
  CONSTRAINT ck_slot_type_rule_range CHECK ((from_minute IS NULL) = (to_minute IS NULL) AND (from_minute IS NULL OR from_minute < to_minute))
);
CREATE INDEX IF NOT EXISTS idx_session_slot_type_rules_hours ON session_slot_type_rules (tenant_id, working_hours_id);
SELECT enforce_tenant_rls('session_slot_type_rules');

CREATE TABLE IF NOT EXISTS doctor_directory_profiles (
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  staff_id  uuid NOT NULL REFERENCES staff(id),
  languages text[] NOT NULL DEFAULT '{}',
  gender    text CHECK (gender IN ('female','male')),
  PRIMARY KEY (tenant_id, staff_id)
);
SELECT enforce_tenant_rls('doctor_directory_profiles');

ALTER TABLE appointments ADD COLUMN IF NOT EXISTS slot_type_code text;

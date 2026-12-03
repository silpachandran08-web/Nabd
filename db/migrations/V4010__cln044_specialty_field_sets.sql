SET lock_timeout = '5s';
-- CLN-044: structured specialty fields. specialty_field_sets is Nabd-defined reference data (no tenant_id, no RLS,
-- SELECT-only for nabd_app): a new field set or version ships as a migration, never from the app. The current version of
-- a set is its highest version; a saved row keeps the schema_version it was validated against.
-- Only fields named in the CLN-044 spec are seeded; everything else is an open item for clinical-safety review
-- (docs/sprints/S29/CLN-044.md). Labels are en only until translated.
CREATE TABLE specialty_field_sets (
  id           text NOT NULL CHECK (id ~ '^[a-z][a-z0-9_]{1,40}$'),
  version      int  NOT NULL DEFAULT 1 CHECK (version > 0),
  profile_code text NOT NULL REFERENCES specialty_profiles (code),
  scope        text NOT NULL CHECK (scope IN ('visit', 'patient')),
  json_schema  jsonb NOT NULL CHECK (jsonb_typeof(json_schema) = 'object' AND json_schema->>'type' = 'object'),
  ui_hints     jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(ui_hints) = 'object'),
  PRIMARY KEY (id, version)
);
CREATE INDEX specialty_field_sets_profile ON specialty_field_sets (profile_code);

INSERT INTO specialty_field_sets (id, profile_code, scope, json_schema, ui_hints) VALUES
('derm_visit', 'DERM', 'visit',
 '{"type":"object","additionalProperties":false,"properties":{"lesion_morphology":{"type":"string","maxLength":500},"distribution":{"type":"string","maxLength":500}}}',
 '{"fields":{"lesion_morphology":{"label":{"en":"Lesion morphology"},"widget":"textarea"},"distribution":{"label":{"en":"Distribution"},"widget":"textarea"}}}'),
('derm_patient', 'DERM', 'patient',
 '{"type":"object","additionalProperties":false,"properties":{"fitzpatrick":{"type":"string","enum":["I","II","III","IV","V","VI"]}}}',
 '{"fields":{"fitzpatrick":{"label":{"en":"Fitzpatrick skin type"},"widget":"chips"}}}'),
('orth_visit', 'ORTH', 'visit',
 '{"type":"object","additionalProperties":false,"properties":{"injury_side":{"type":"string","enum":["left","right"]}}}',
 '{"fields":{"injury_side":{"label":{"en":"Side"},"widget":"chips","options":{"left":{"en":"Left"},"right":{"en":"Right"}}}}}'),
('gyn_visit', 'GYN', 'visit',
 '{"type":"object","additionalProperties":false,"properties":{"lmp":{"type":"string","format":"date"}}}',
 '{"fields":{"lmp":{"label":{"en":"Last menstrual period"},"widget":"date"}}}'),
('ayu_patient', 'AYU', 'patient',
 '{"type":"object","additionalProperties":false,"properties":{"prakriti":{"type":"string","maxLength":200}}}',
 '{"fields":{"prakriti":{"label":{"en":"Prakriti"},"widget":"text"}}}');

DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON specialty_field_sets FROM nabd_app;
    GRANT SELECT ON specialty_field_sets TO nabd_app;
  END IF;
END $$;

UPDATE specialty_profiles p SET config = jsonb_set(config, '{fieldSets}',
    (SELECT jsonb_agg(f.id ORDER BY f.id) FROM specialty_field_sets f WHERE f.profile_code = p.code)),
  config_version = config_version + 1
 WHERE EXISTS (SELECT 1 FROM specialty_field_sets f WHERE f.profile_code = p.code);

-- One row per (visit, field set); a signed visit changes only through the amendment flow (CLN-006), audited by the service.
CREATE TABLE specialty_observations (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  patient_id     uuid NOT NULL,
  queue_entry_id uuid NOT NULL REFERENCES queue_entries (id),
  profile_code   text NOT NULL REFERENCES specialty_profiles (code),
  field_set_id   text NOT NULL,
  schema_version int  NOT NULL CHECK (schema_version > 0),
  "values"       jsonb NOT NULL CHECK (jsonb_typeof("values") = 'object'),
  recorded_by    uuid NOT NULL,
  recorded_at    timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT fk_specialty_observations_patient FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT fk_specialty_observations_field_set FOREIGN KEY (field_set_id, schema_version) REFERENCES specialty_field_sets (id, version),
  CONSTRAINT uq_specialty_observations_visit_set UNIQUE (tenant_id, queue_entry_id, field_set_id)
);
CREATE INDEX idx_specialty_observations_patient ON specialty_observations (tenant_id, patient_id);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_specialty_observations_values ON specialty_observations USING gin ("values");
SELECT enforce_tenant_rls('specialty_observations');

-- Current patient-level attribute (e.g. Fitzpatrick type); every change is also appended to the events table.
CREATE TABLE specialty_patient_attributes (
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  patient_id     uuid NOT NULL,
  key            text NOT NULL CHECK (key ~ '^[a-z][a-z0-9_]{1,40}$'),
  value          jsonb NOT NULL,
  schema_version int  NOT NULL CHECK (schema_version > 0),
  recorded_by    uuid NOT NULL,
  recorded_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, patient_id, key),
  CONSTRAINT fk_specialty_patient_attributes_patient FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
SELECT enforce_tenant_rls('specialty_patient_attributes');

CREATE TABLE specialty_patient_attribute_events (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  patient_id     uuid NOT NULL,
  key            text NOT NULL,
  before         jsonb,
  after          jsonb NOT NULL,
  schema_version int  NOT NULL CHECK (schema_version > 0),
  actor_id       uuid NOT NULL,
  occurred_at    timestamptz NOT NULL DEFAULT clock_timestamp(),
  CONSTRAINT fk_specialty_patient_attribute_events_patient FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE INDEX idx_specialty_patient_attribute_events ON specialty_patient_attribute_events (tenant_id, patient_id, key, occurred_at);

CREATE OR REPLACE FUNCTION specialty_patient_attribute_events_immutable() RETURNS trigger AS $$
BEGIN
  RAISE EXCEPTION 'specialty_patient_attribute_events is append-only: % is not permitted', TG_OP
    USING ERRCODE = 'integrity_constraint_violation';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_specialty_patient_attribute_events_no_update BEFORE UPDATE ON specialty_patient_attribute_events
  FOR EACH ROW EXECUTE FUNCTION specialty_patient_attribute_events_immutable();
CREATE TRIGGER trg_specialty_patient_attribute_events_no_delete BEFORE DELETE ON specialty_patient_attribute_events
  FOR EACH ROW EXECUTE FUNCTION specialty_patient_attribute_events_immutable();
CREATE TRIGGER trg_specialty_patient_attribute_events_no_truncate BEFORE TRUNCATE ON specialty_patient_attribute_events
  FOR EACH STATEMENT EXECUTE FUNCTION specialty_patient_attribute_events_immutable();
SELECT enforce_tenant_rls('specialty_patient_attribute_events');

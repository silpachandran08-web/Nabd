SET lock_timeout = '5s';
-- CLN-048: the clinic's procedure catalogue (peels, lasers, minor procedures) and one row per recorded session. A catalogue item
-- names the charge code that prices it (charge_catalogue, billing) and so the CLN-014 consent form matched to that code; its
-- care texts and Fitzpatrick fluence ceilings are clinic-authored: nothing is seeded, no clinical value is invented.
CREATE TABLE procedure_catalogue (
  id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id             uuid NOT NULL REFERENCES tenants (id),
  profile_code          text NOT NULL REFERENCES specialty_profiles (code),
  name                  text NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
  charge_code           text NOT NULL CHECK (length(charge_code) BETWEEN 1 AND 64),
  kind                  text NOT NULL CHECK (kind IN ('peel', 'laser', 'other')),
  session_field_set_id  text NOT NULL CHECK (session_field_set_id IN ('derm_peel_session', 'derm_laser_session', 'procedure_session')),
  pre_care              text CHECK (length(pre_care) <= 5000),
  post_care             text CHECK (length(post_care) <= 5000),
  -- {"V": 12.5}: highest fluence (J/cm2) the clinic's CSO allows for that Fitzpatrick type; a type not listed has no ceiling
  fluence_limits        jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(fluence_limits) = 'object'),
  active                boolean NOT NULL DEFAULT true,
  created_by            uuid NOT NULL,
  created_at            timestamptz NOT NULL DEFAULT now(),
  updated_at            timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT uq_procedure_catalogue_name UNIQUE (tenant_id, profile_code, name)
);
SELECT enforce_tenant_rls('procedure_catalogue');

CREATE TABLE procedure_sessions (
  id                     uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id              uuid NOT NULL REFERENCES tenants (id),
  patient_id             uuid NOT NULL,
  queue_entry_id         uuid NOT NULL REFERENCES queue_entries (id),
  procedure_id           uuid NOT NULL REFERENCES procedure_catalogue (id),
  procedure_order_id     uuid NOT NULL REFERENCES procedure_orders (id),
  package_instance_item_id uuid REFERENCES package_instance_items (id),
  settings               jsonb NOT NULL CHECK (jsonb_typeof(settings) = 'object'),
  reaction_grade         smallint NOT NULL CHECK (reaction_grade BETWEEN 0 AND 4),
  fitzpatrick            text CHECK (fitzpatrick IN ('I', 'II', 'III', 'IV', 'V', 'VI')),
  warning_reason         text CHECK (length(warning_reason) <= 500),
  photo_id               uuid REFERENCES clinical_photos (id),
  next_due_on            date,
  performed_by           uuid NOT NULL,
  performed_at           timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT fk_procedure_sessions_patient FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT uq_procedure_sessions_order UNIQUE (tenant_id, procedure_order_id)
);
CREATE INDEX idx_procedure_sessions_patient ON procedure_sessions (tenant_id, patient_id, performed_at DESC);
SELECT enforce_tenant_rls('procedure_sessions');

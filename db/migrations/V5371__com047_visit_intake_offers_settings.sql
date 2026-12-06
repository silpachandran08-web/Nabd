SET lock_timeout = '5s';
-- COM-047: the clinic's switch (no row = OFF: the intake is opt-in per clinic, FRD RCP-06 defers it to Phase 3) and the offer made for
-- one appointment. The Flow token the patient's message carries is random; only its SHA-256 is kept here, so a database read cannot
-- open a Flow. A token is bound to one appointment, expires, and is used once (consumed_at) when the submission is stored.
CREATE TABLE visit_intake_settings (
  tenant_id  uuid PRIMARY KEY REFERENCES tenants(id),
  enabled    boolean NOT NULL DEFAULT false,
  updated_by uuid REFERENCES staff(id),
  updated_at timestamptz NOT NULL DEFAULT now()
);
SELECT enforce_tenant_rls('visit_intake_settings');

CREATE TABLE visit_intake_offers (
  id             uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  appointment_id uuid NOT NULL REFERENCES appointments(id),
  patient_id     uuid NOT NULL REFERENCES patients(id),
  token_hash     bytea NOT NULL,
  request_id     uuid,
  expires_at     timestamptz NOT NULL,
  consumed_at    timestamptz,
  created_at     timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_visit_intake_offer_appointment ON visit_intake_offers (tenant_id, appointment_id);
CREATE UNIQUE INDEX uq_visit_intake_offer_token ON visit_intake_offers (token_hash);
SELECT enforce_tenant_rls('visit_intake_offers');
SELECT nabd_adopt_definer_functions();

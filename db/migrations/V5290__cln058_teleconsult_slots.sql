SET lock_timeout = '5s';
-- CLN-058: prepaid teleconsult slots. Expand-only: a class on the appointment (ambulatory default), a payment hold on it, the clinic's
-- switch (off by default, owner acknowledgement kept), each doctor's teleconsult fee and duration, and one lifecycle row per video
-- booking (held -> paid | expired) so the payment-before-link rule and the notices are decided from stored state, not guessed.
-- The doctor's fee is a charge code in the price master: the amount is read when the patient picks a slot, never copied here.
-- Owned by queue (scheduling). Non-PHI except teleconsult_visits.patient_id (an id, no name).
ALTER TABLE appointments
  ADD COLUMN IF NOT EXISTS class text NOT NULL DEFAULT 'ambulatory',
  ADD COLUMN IF NOT EXISTS hold_expires_at timestamptz;
ALTER TABLE appointments ADD CONSTRAINT appointments_class_ck CHECK (class IN ('ambulatory', 'teleconsult')) NOT VALID;
-- migration-lint: allow MIG-001 partial index (only rows with a hold, a handful at any time) so it builds instantly; CONCURRENTLY cannot run in the Flyway transaction (V150 precedent)
CREATE INDEX IF NOT EXISTS idx_appointments_hold ON appointments (tenant_id, hold_expires_at) WHERE hold_expires_at IS NOT NULL;

CREATE TABLE tenant_teleconsult_settings (
  tenant_id        uuid PRIMARY KEY REFERENCES tenants (id),
  enabled          boolean NOT NULL DEFAULT false,
  acknowledged_by  uuid,
  acknowledged_at  timestamptz,
  ack_version      text,
  updated_at       timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE tenant_teleconsult_settings ADD CONSTRAINT tenant_teleconsult_ack_ck
  CHECK (NOT enabled OR (acknowledged_by IS NOT NULL AND acknowledged_at IS NOT NULL AND ack_version IS NOT NULL)) NOT VALID;
SELECT enforce_tenant_rls('tenant_teleconsult_settings');

CREATE TABLE doctor_teleconsult_settings (
  tenant_id       uuid NOT NULL REFERENCES tenants (id),
  staff_id        uuid NOT NULL,
  enabled         boolean NOT NULL DEFAULT false,
  fee_charge_code text,
  slot_minutes    int,
  updated_by      uuid,
  updated_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, staff_id)
);
ALTER TABLE doctor_teleconsult_settings ADD CONSTRAINT doctor_teleconsult_ck
  CHECK (NOT enabled OR (fee_charge_code IS NOT NULL AND slot_minutes BETWEEN 5 AND 120)) NOT VALID;
SELECT enforce_tenant_rls('doctor_teleconsult_settings');

CREATE TABLE teleconsult_visits (
  tenant_id            uuid NOT NULL REFERENCES tenants (id),
  appointment_id       uuid NOT NULL,
  patient_id           uuid NOT NULL,
  doctor_id            uuid NOT NULL,
  starts_at            timestamptz NOT NULL,
  fee_minor            bigint NOT NULL,
  currency             text NOT NULL,
  intent_id            uuid,
  state                text NOT NULL DEFAULT 'held',
  paid_at              timestamptz,
  released_at          timestamptz,
  confirm_notified_at  timestamptz,
  join_requested_at    timestamptz,
  expired_notified_at  timestamptz,
  created_at           timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, appointment_id)
);
ALTER TABLE teleconsult_visits ADD CONSTRAINT teleconsult_visits_state_ck CHECK (state IN ('held', 'paid', 'expired')) NOT VALID;
ALTER TABLE teleconsult_visits ADD CONSTRAINT teleconsult_visits_fee_ck CHECK (fee_minor > 0) NOT VALID;
CREATE INDEX idx_teleconsult_visits_state ON teleconsult_visits (tenant_id, state, starts_at);
SELECT enforce_tenant_rls('teleconsult_visits');

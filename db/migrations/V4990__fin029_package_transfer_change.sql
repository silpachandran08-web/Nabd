SET lock_timeout = '5s';
-- FIN-029: remaining sessions move to a family-linked member once the current holder confirms with an OTP (one transfer per
-- instance, expiry untouched), and an active package can be replaced by another one (pro-rated credit note + new invoice).
-- An instance that was replaced ends as 'replaced' and points at its successor; the patient never sees that as an end state.
ALTER TABLE package_instances DROP CONSTRAINT package_instances_status_check;
ALTER TABLE package_instances ADD CONSTRAINT package_instances_status_check
  CHECK (status IN ('active', 'completed', 'refunded', 'cancelled', 'replaced')) NOT VALID;
ALTER TABLE package_instances VALIDATE CONSTRAINT package_instances_status_check;

ALTER TABLE package_instances
  ADD COLUMN IF NOT EXISTS replaced_by_instance_id uuid REFERENCES package_instances(id),
  ADD COLUMN IF NOT EXISTS transfer_count int NOT NULL DEFAULT 0 CHECK (transfer_count BETWEEN 0 AND 1),
  ADD COLUMN IF NOT EXISTS original_patient_id uuid REFERENCES patients(id);

-- One row per transfer attempt. otp_ref is a salted hash of the holder's code (never the code); the attempts column counts wrong codes.
CREATE TABLE package_transfers (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id       uuid NOT NULL REFERENCES tenants(id),
  instance_id     uuid NOT NULL REFERENCES package_instances(id),
  from_patient_id uuid NOT NULL REFERENCES patients(id),
  to_patient_id   uuid NOT NULL REFERENCES patients(id),
  status          text NOT NULL DEFAULT 'pending_otp' CHECK (status IN ('pending_otp', 'completed', 'expired', 'cancelled')),
  otp_ref         text,
  otp_expires_at  timestamptz,
  otp_attempts    smallint NOT NULL DEFAULT 0,
  requested_by    uuid NOT NULL REFERENCES staff(id),
  completed_at    timestamptz,
  created_at      timestamptz NOT NULL DEFAULT now(),
  CHECK (from_patient_id <> to_patient_id)
);
SELECT enforce_tenant_rls('package_transfers');
CREATE UNIQUE INDEX uq_package_transfers_completed ON package_transfers (tenant_id, instance_id) WHERE status = 'completed';
CREATE UNIQUE INDEX uq_package_transfers_pending ON package_transfers (tenant_id, instance_id) WHERE status = 'pending_otp';

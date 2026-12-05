SET lock_timeout = '5s';
-- PHL-017: the pharmacist's verification before an in-house dispense. One header row per "Verify" press (the latest unconsumed one
-- authorises the next dispense of the worklist entry, once: consumed_dispense_id), and one decision row per line and alert
-- (ok / override with a reason / refuse with a reason). The rows are the hazard-log evidence of every pharmacist override.
CREATE TABLE dispense_verifications (
  id                   uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id            uuid NOT NULL REFERENCES tenants (id),
  worklist_entry_id    uuid NOT NULL REFERENCES pharmacy_worklist_entries (id),
  verified_by          uuid NOT NULL REFERENCES staff (id),
  verified_at          timestamptz NOT NULL DEFAULT now(),
  consumed_dispense_id uuid REFERENCES dispenses (id),
  consumed_at          timestamptz,
  CONSTRAINT dispense_verifications_consumed_both CHECK ((consumed_dispense_id IS NULL) = (consumed_at IS NULL))
);
CREATE INDEX idx_dispense_verifications_entry ON dispense_verifications (tenant_id, worklist_entry_id, verified_at DESC);
SELECT enforce_tenant_rls('dispense_verifications');

-- line_ref = the prescription item; item_id = the stocked item that would be dispensed (after any substitution), null for a refused line
-- with no item chosen; alert_code null = the line raised nothing that needs a decision.
CREATE TABLE dispense_verification_decisions (
  id                uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id         uuid NOT NULL REFERENCES tenants (id),
  verification_id   uuid NOT NULL REFERENCES dispense_verifications (id),
  worklist_entry_id uuid NOT NULL REFERENCES pharmacy_worklist_entries (id),
  line_ref          uuid NOT NULL,
  item_id           uuid,
  alert_code        text CHECK (length(alert_code) <= 200),
  decision          text NOT NULL CHECK (decision IN ('ok', 'override', 'refuse')),
  reason            text CHECK (length(reason) <= 500),
  decided_by        uuid NOT NULL REFERENCES staff (id),
  decided_at        timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT dispense_verification_decisions_reason CHECK (decision = 'ok' OR length(btrim(reason)) > 0)
);
CREATE INDEX idx_dispense_verification_decisions_v ON dispense_verification_decisions (tenant_id, verification_id);
SELECT enforce_tenant_rls('dispense_verification_decisions');

-- Shown on the dispense record (verified_by already exists; from PHL-017 it is the verifying pharmacist).
ALTER TABLE dispenses ADD COLUMN verified_at timestamptz;

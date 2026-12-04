SET lock_timeout = '5s';
-- PHL-031: refill reminders and refill requests.
--   refill_schedules: one row per dispensed line: when the supply runs out minus the lead days (the clinic-local date the reminder is due).
--     self_serve = the line's schedule class allows a patient-tapped refill (pharmacy_schedule_rules.refill_self_serve_allowed); false = "please visit".
--     status scheduled -> sent (reminder asked of the notification port) | skipped (opted out / no consent / no template) | requested | cancelled.
--   refill_requests: a patient's "Refill please" (or the desk's). Restricted classes need approved_by before they can be packed (409 approval-required).
CREATE TABLE refill_schedules (
  id               uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id        uuid NOT NULL REFERENCES tenants (id),
  patient_id       uuid NOT NULL,
  dispense_line_id uuid NOT NULL REFERENCES dispense_lines (id),
  due_on           date NOT NULL,
  self_serve       boolean NOT NULL,
  status           text NOT NULL DEFAULT 'scheduled' CHECK (status IN ('scheduled', 'sent', 'skipped', 'requested', 'cancelled')),
  sent_at          timestamptz,
  created_at       timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, dispense_line_id)
);
CREATE INDEX idx_refill_schedules_due ON refill_schedules (tenant_id, due_on) WHERE status = 'scheduled';
SELECT enforce_tenant_rls('refill_schedules');

CREATE TABLE refill_requests (
  id                 uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id          uuid NOT NULL REFERENCES tenants (id),
  patient_id         uuid NOT NULL,
  source_schedule_id uuid NOT NULL REFERENCES refill_schedules (id),
  status             text NOT NULL DEFAULT 'requested' CHECK (status IN ('requested', 'approved', 'packed', 'collected', 'declined')),
  approved_by        uuid REFERENCES staff (id),
  packed_at          timestamptz,
  created_at         timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, source_schedule_id)
);
CREATE INDEX idx_refill_requests_open ON refill_requests (tenant_id, created_at DESC, id DESC);
SELECT enforce_tenant_rls('refill_requests');

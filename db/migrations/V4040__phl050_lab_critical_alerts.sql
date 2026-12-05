SET lock_timeout = '5s';
-- PHL-050: a validated critical value opens an alert; a worker walks the escalation chain until a doctor acknowledges.
-- The state of the chain lives here (step, next_step_at, the per-step log), so a restarted job neither skips nor repeats a step.

CREATE TABLE lab_critical_alerts (
  id                  uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id           uuid NOT NULL REFERENCES tenants (id),
  result_id           uuid NOT NULL REFERENCES lab_results (id),
  order_id            uuid NOT NULL REFERENCES lab_orders (id),
  patient_id          uuid NOT NULL REFERENCES patients (id),
  ordering_doctor_id  uuid REFERENCES staff (id),
  raised_by           uuid NOT NULL REFERENCES staff (id), -- the validator: the "lab manager" who must phone at the last step
  step                int NOT NULL DEFAULT 0 CHECK (step >= 0), -- the last step finished (0 = none yet)
  next_step_at        timestamptz,                              -- null = the chain is finished
  status              text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'acknowledged', 'expired_logged')),
  failed_attempts     int NOT NULL DEFAULT 0 CHECK (failed_attempts >= 0), -- of the step in progress
  acknowledged_by     uuid REFERENCES staff (id),
  acknowledged_at     timestamptz,
  action_note         text CHECK (length(action_note) <= 500),
  created_at          timestamptz NOT NULL DEFAULT now(),
  CHECK (status <> 'acknowledged' OR acknowledged_at IS NOT NULL)
);
CREATE INDEX idx_lab_critical_alerts_due ON lab_critical_alerts (tenant_id, status, next_step_at);
-- one open alert per result: a repeated validation call cannot raise it twice; an amendment after it closed raises a new one
CREATE UNIQUE INDEX uq_lab_critical_alerts_open ON lab_critical_alerts (tenant_id, result_id) WHERE status = 'open';
SELECT enforce_tenant_rls('lab_critical_alerts');

-- what each step did; the primary key is what makes a step happen once
CREATE TABLE lab_critical_alert_steps (
  alert_id   uuid NOT NULL REFERENCES lab_critical_alerts (id),
  tenant_id  uuid NOT NULL REFERENCES tenants (id),
  step       int NOT NULL CHECK (step > 0),
  target_kind text NOT NULL,
  channel    text NOT NULL,
  outcome    text NOT NULL CHECK (outcome IN ('done', 'gave_up')), -- gave_up: the send failed repeatedly; the chain moved on and says so
  detail     text CHECK (length(detail) <= 300),
  at         timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (alert_id, step)
);
SELECT enforce_tenant_rls('lab_critical_alert_steps');

CREATE TABLE lab_critical_call_logs (
  id          uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id   uuid NOT NULL REFERENCES tenants (id),
  alert_id    uuid NOT NULL REFERENCES lab_critical_alerts (id),
  called_name text NOT NULL CHECK (length(called_name) BETWEEN 1 AND 120),
  outcome     text NOT NULL CHECK (outcome IN ('reached', 'no_answer', 'voicemail')),
  read_back   boolean NOT NULL,
  note        text CHECK (length(note) <= 500),
  logged_at   timestamptz NOT NULL DEFAULT now(),
  logged_by   uuid NOT NULL REFERENCES staff (id)
);
CREATE INDEX idx_lab_critical_call_logs_alert ON lab_critical_call_logs (tenant_id, alert_id, logged_at);
SELECT enforce_tenant_rls('lab_critical_call_logs');

-- a clinic's own chain; no rows = the built-in default (1 ordering doctor in-app at 0 min, 2 doctor WhatsApp/SMS at 5, 3 duty doctor or owner at 10, 4 lab manager at 15)
CREATE TABLE lab_escalation_chains (
  id            uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id     uuid NOT NULL REFERENCES tenants (id),
  step          int NOT NULL CHECK (step BETWEEN 1 AND 10),
  delay_minutes int NOT NULL CHECK (delay_minutes BETWEEN 0 AND 120), -- minutes after the alert was raised
  target_kind   text NOT NULL CHECK (target_kind IN ('ordering_doctor', 'duty_doctor', 'owner', 'lab_manager')),
  channel       text NOT NULL CHECK (channel IN ('in_app', 'whatsapp')),
  UNIQUE (tenant_id, step)
);
SELECT enforce_tenant_rls('lab_escalation_chains');

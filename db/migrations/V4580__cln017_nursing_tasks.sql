SET lock_timeout = '5s';
-- CLN-017: a doctor hands a task (dressing, injection, call back) to a nurse or a nurse role. Acknowledge is a compare-and-set on status
-- ('open' -> 'acknowledged'): one winner. escalated_at is set once by the escalation job when an unacknowledged task is overdue by the
-- clinic's delay. details is free text typed by staff: classified phi, never logged. is_charge_nurse marks who the escalation tells.
CREATE TABLE nursing_tasks (
  id                 uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id          uuid NOT NULL REFERENCES tenants (id),
  patient_id         uuid NOT NULL,
  queue_entry_id     uuid REFERENCES queue_entries (id),
  created_by         uuid NOT NULL REFERENCES staff (id),
  assignee_staff_id  uuid REFERENCES staff (id),
  assignee_role      text,
  title              text NOT NULL CHECK (length(title) BETWEEN 1 AND 120),
  details            text CHECK (details IS NULL OR length(details) <= 1000),
  due_at             timestamptz NOT NULL,
  status             text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'acknowledged', 'done', 'declined', 'cancelled')),
  acknowledged_by    uuid REFERENCES staff (id),
  acknowledged_at    timestamptz,
  completed_at       timestamptz,
  completion_note    text CHECK (completion_note IS NULL OR length(completion_note) <= 1000),
  escalated_at       timestamptz,
  declined_by        uuid REFERENCES staff (id),
  decline_reason     text CHECK (decline_reason IS NULL OR length(decline_reason) <= 500),
  created_at         timestamptz NOT NULL DEFAULT now(),
  CHECK (assignee_staff_id IS NOT NULL OR assignee_role IS NOT NULL),
  FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE INDEX idx_nursing_tasks_status_due ON nursing_tasks (tenant_id, status, due_at);
CREATE INDEX idx_nursing_tasks_queue_entry ON nursing_tasks (tenant_id, queue_entry_id) WHERE queue_entry_id IS NOT NULL;
SELECT enforce_tenant_rls('nursing_tasks');

ALTER TABLE staff ADD COLUMN is_charge_nurse boolean NOT NULL DEFAULT false;
SELECT nabd_adopt_definer_functions();

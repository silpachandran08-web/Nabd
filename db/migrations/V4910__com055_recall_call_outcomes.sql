SET lock_timeout = '5s';
-- COM-055: the desk's call log for recalls that reached 'callback'. One row per call; attempts = rows, the last row's outcome and
-- snooze_until drive the callback list (a snoozed recall leaves the list until that date). The recall's own status changes only for
-- 'booked' (booked_appointment_id), 'declined' and 'closed' (cancelled); the rows go with the recall (erasure deletes recall_orders).
CREATE TABLE recall_call_outcomes (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  recall_id      uuid NOT NULL REFERENCES recall_orders(id) ON DELETE CASCADE,
  staff_id       uuid NOT NULL,
  outcome        text NOT NULL CHECK (outcome IN ('booked', 'declined', 'no_answer', 'wrong_number', 'snoozed', 'closed')),
  snooze_until   date,
  appointment_id uuid,
  at             timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT recall_call_outcomes_staff_fk FOREIGN KEY (tenant_id, staff_id) REFERENCES staff (tenant_id, id)
);
CREATE INDEX idx_recall_call_outcomes_recall ON recall_call_outcomes (tenant_id, recall_id, at DESC);
SELECT enforce_tenant_rls('recall_call_outcomes');

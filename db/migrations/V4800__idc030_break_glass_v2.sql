SET lock_timeout = '5s';
-- IDC-030: break-glass v2. 'escalated' becomes a review outcome (the reviewer passes it up), a grant not reviewed 72 h after it
-- ended is escalated to the owners once (escalated_at stamps it), and the escalation is a third in-app alert kind.
-- New grants always carry a patient (enforced by the API: the PEP lifts the visibility rules for that patient only); rows from
-- before this story keep a null patient_id and lift nothing (fail closed), so the column stays nullable here.
ALTER TABLE break_glass_grants DROP CONSTRAINT IF EXISTS break_glass_grants_review_outcome_check;
ALTER TABLE break_glass_grants ADD CONSTRAINT break_glass_grants_review_outcome_check
  CHECK (review_outcome IN ('justified', 'not_justified', 'escalated')) NOT VALID;
ALTER TABLE break_glass_grants VALIDATE CONSTRAINT break_glass_grants_review_outcome_check;
ALTER TABLE break_glass_grants ADD COLUMN IF NOT EXISTS escalated_at timestamptz;

ALTER TABLE break_glass_alerts DROP CONSTRAINT IF EXISTS break_glass_alerts_kind_check;
ALTER TABLE break_glass_alerts ADD CONSTRAINT break_glass_alerts_kind_check
  CHECK (kind IN ('activated', 'review_reminder', 'review_escalation')) NOT VALID;
ALTER TABLE break_glass_alerts VALIDATE CONSTRAINT break_glass_alerts_kind_check;

-- ids only, across clinics, like due_break_glass_reminders (V3280); each grant is stamped in its own tenant transaction.
CREATE OR REPLACE FUNCTION due_break_glass_escalations(p_now timestamptz)
RETURNS TABLE (tenant_id uuid, id uuid)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT g.tenant_id, g.id FROM break_glass_grants g
  WHERE g.reviewed_at IS NULL AND g.escalated_at IS NULL
    AND LEAST(COALESCE(g.deactivated_at, g.expires_at), g.expires_at) <= p_now - interval '72 hours'
  ORDER BY g.activated_at LIMIT 500;
$$;
REVOKE ALL ON FUNCTION due_break_glass_escalations(timestamptz) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION due_break_glass_escalations(timestamptz) TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();

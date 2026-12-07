SET lock_timeout = '5s';
-- IN-4e: the append-only delete guard on complaint_events (V5531) must stand aside for clinic erasure (ADM-016, V3420/V5210 pattern),
-- or the erasure saga fails on it. UPDATE guard is untouched.
DROP TRIGGER IF EXISTS trg_complaint_events_no_delete ON complaint_events;
CREATE TRIGGER trg_complaint_events_no_delete BEFORE DELETE ON complaint_events
  FOR EACH ROW WHEN (NOT (COALESCE(current_setting('app.tenant_erasure', true), '') <> '' AND nabd_tenant_erasure_caller()))
  EXECUTE FUNCTION complaint_events_no_update();

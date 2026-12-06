SET lock_timeout = '5s';
-- CLN-044 follow-up (S29 QA, Adm016): the append-only delete trigger on specialty_patient_attribute_events
-- must stand aside for clinic erasure (ADM-016), like every other delete trigger on a clinic table (V3920 pattern).
DROP TRIGGER IF EXISTS trg_specialty_patient_attribute_events_no_delete ON specialty_patient_attribute_events;
CREATE TRIGGER trg_specialty_patient_attribute_events_no_delete BEFORE DELETE ON specialty_patient_attribute_events
  FOR EACH ROW WHEN (NOT (COALESCE(current_setting('app.tenant_erasure', true), '') <> '' AND nabd_tenant_erasure_caller()))
  EXECUTE FUNCTION specialty_patient_attribute_events_immutable();

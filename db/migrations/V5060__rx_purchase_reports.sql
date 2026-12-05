SET lock_timeout = '5s';
-- CLN-027 (PHR-11, CEO-25): capture-only adherence aid. Did the patient buy the medicines of their last signed prescription, and roughly where.
-- Purpose-specific consent 'adherence_aid' (never monetised, exported or shared with pharmacies); one row per prescription, changed in place.

-- Extend the consent purpose list in place (same technique as V1851) so purposes other migrations added stay allowed.
DO $$
DECLARE d text;
BEGIN
  SELECT pg_get_constraintdef(oid) INTO d FROM pg_constraint
   WHERE conrelid = 'consents'::regclass AND conname = 'consents_consent_type_check';
  IF d IS NULL OR position('ARRAY[' IN d) = 0 THEN
    RAISE EXCEPTION 'consents_consent_type_check has an unexpected shape: %', d;
  END IF;
  IF position('''adherence_aid''' IN d) = 0 THEN
    ALTER TABLE consents DROP CONSTRAINT consents_consent_type_check;
    EXECUTE format('ALTER TABLE consents ADD CONSTRAINT consents_consent_type_check %s',
                   replace(d, 'ARRAY[', 'ARRAY[''adherence_aid''::text, '));
  END IF;
END $$;

CREATE TABLE rx_purchase_reports (
  tenant_id       uuid        NOT NULL REFERENCES tenants(id),
  prescription_id uuid        NOT NULL REFERENCES prescriptions(id),
  patient_id      uuid        NOT NULL,
  bought          text        NOT NULL CHECK (bought IN ('all', 'some', 'none')),
  where_kind      text        CHECK (where_kind IN ('this_clinic', 'other_pharmacy', 'online', 'unknown')),
  source          text        NOT NULL CHECK (source IN ('desk', 'bot')),
  recorded_by     uuid,
  recorded_at     timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, prescription_id),
  CONSTRAINT rx_purchase_reports_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT rx_purchase_reports_staff_fk FOREIGN KEY (tenant_id, recorded_by) REFERENCES staff (tenant_id, id),
  CONSTRAINT rx_purchase_reports_where_chk CHECK (bought <> 'none' OR where_kind IS NULL)
);
-- the doctor's summary and the desk question read the newest report of one patient
CREATE INDEX idx_rx_purchase_reports_patient ON rx_purchase_reports (tenant_id, patient_id, recorded_at DESC);
SELECT enforce_tenant_rls('rx_purchase_reports');

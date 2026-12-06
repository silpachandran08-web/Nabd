SET lock_timeout = '5s';
-- IDC-044 (doc 07 s5.2): what the consent-scoped record adapter's role (nabd_exchange_reader, infra/db/bootstrap-exchange-reader-role.sql) may
-- read: SELECT on the clinical tables the bundle is built from, and nothing else. Column grants on patients, staff and tenants keep the phone,
-- address, national-id ciphertext, credentials and settings out of its reach. No table, column or function is created here (so nothing for
-- enforce_tenant_rls, nabd_adopt_definer_functions or classification.yaml); the tenant row policies already confine every one of these tables to
-- app_tenant_id(), and the adapter never sets the widening setting. The role is created outside Flyway (it needs a superuser), so the grant is
-- a no-op where it does not exist yet; re-running this file after creating it is safe.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_exchange_reader') THEN
    GRANT USAGE ON SCHEMA public TO nabd_exchange_reader;
    GRANT SELECT ON queue_entries, clinical_notes, note_amendments, prescriptions, prescription_items, lab_results, lab_order_items, lab_orders,
      lab_tests, lab_reports, vitals, patient_allergies, chronic_conditions, clinical_documents TO nabd_exchange_reader;
    GRANT SELECT (id, tenant_id, mrn, name, gender, dob) ON patients TO nabd_exchange_reader;
    GRANT SELECT (id, tenant_id, name) ON staff TO nabd_exchange_reader;
    GRANT SELECT (id, name) ON tenants TO nabd_exchange_reader;
  END IF;
END $$;

SET lock_timeout = '5s';
-- OPS-003: two grants V210 gave too widely. (1) nabd_app is DML-only and never migrates (flyway.enabled=false), so it must not be
-- able to rewrite the Flyway ledger: a forged row could mark a migration applied or hide a changed checksum. (2) nabd_reports
-- got SELECT on every public table, which includes owners.pin_hash; the reports role reads owners without that column only.
DO $$
DECLARE
  cols text;
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') AND to_regclass('public.flyway_schema_history') IS NOT NULL THEN
    REVOKE ALL ON public.flyway_schema_history FROM nabd_app;
  END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_reports') THEN
    SELECT string_agg(quote_ident(attname), ', ') INTO cols
      FROM pg_attribute WHERE attrelid = 'public.owners'::regclass AND attnum > 0 AND NOT attisdropped AND attname <> 'pin_hash';
    REVOKE SELECT ON public.owners FROM nabd_reports;
    EXECUTE format('GRANT SELECT (%s) ON public.owners TO nabd_reports', cols);
  END IF;
END $$;

-- IDC-044 / doc 07 s5.2: the consent-scoped record adapter's login role. Run ONCE per database (per region), AFTER bootstrap-roles.sql and
-- BEFORE the migrate job (V5340 grants to it only when it exists), as a superuser:
--   psql -v ON_ERROR_STOP=1 -v exchange_reader_pw="$EXCHANGE_READER_PW" -d nabd -f infra/db/bootstrap-exchange-reader-role.sql
-- The password comes from the secret manager / CI secrets, never from this file. Safe to re-run (also rotates the password).
--
--   nabd_exchange_reader  SELECT only, on the clinical tables V5340 names (no INSERT/UPDATE/DELETE anywhere), NOBYPASSRLS, owns nothing, member
--                         of no other role. The adapter sets app.tenant_id to the PROVIDING facility for one build and never sets
--                         accessible_tenant_ids, so row security alone confines it to that one tenant.
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_exchange_reader') THEN
    CREATE ROLE nabd_exchange_reader LOGIN NOSUPERUSER NOBYPASSRLS NOCREATEROLE;
  END IF;
END $$;

ALTER ROLE nabd_exchange_reader PASSWORD :'exchange_reader_pw';
ALTER ROLE nabd_exchange_reader SET statement_timeout = '5s';
ALTER ROLE nabd_exchange_reader SET lock_timeout = '3s';
ALTER ROLE nabd_exchange_reader SET idle_in_transaction_session_timeout = '15s';
ALTER ROLE nabd_exchange_reader SET default_transaction_read_only = on;

DO $$
BEGIN
  EXECUTE format('GRANT CONNECT ON DATABASE %I TO nabd_exchange_reader', current_database());
END $$;

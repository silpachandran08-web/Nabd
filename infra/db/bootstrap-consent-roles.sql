-- IDC-040 / ADR-08: the consent plane's own roles. Run ONCE per database (per region), AFTER bootstrap-roles.sql, as a superuser:
--   psql -v ON_ERROR_STOP=1 -v consent_owner_pw="$CONSENT_OWNER_PW" -v exchange_pw="$EXCHANGE_PW" -d nabd -f infra/db/bootstrap-consent-roles.sql
-- Passwords come from the secret manager / CI secrets, never from this file. Safe to re-run (also rotates passwords).
--
--   nabd_consent_owner  owns the consent schema and every object in it, including the SECURITY DEFINER state-transition functions;
--                       runs the consent Flyway (ConsentMigrateMain) only. NOBYPASSRLS.
--   nabd_exchange       the exchange service's runtime role: SELECT on the tables and EXECUTE on the transition functions, nothing
--                       else (no INSERT, UPDATE or DELETE on any table), owns nothing, NOBYPASSRLS.
-- Neither role is a member of (or granted anything on) the tenant plane or the identity plane; nabd_app/nabd_reports get nothing here.
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_consent_owner') THEN
    CREATE ROLE nabd_consent_owner LOGIN NOSUPERUSER NOBYPASSRLS NOCREATEROLE;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_exchange') THEN
    CREATE ROLE nabd_exchange LOGIN NOSUPERUSER NOBYPASSRLS NOCREATEROLE;
  END IF;
END $$;

ALTER ROLE nabd_consent_owner PASSWORD :'consent_owner_pw';
ALTER ROLE nabd_exchange PASSWORD :'exchange_pw';
ALTER ROLE nabd_consent_owner SET search_path = consent, pg_catalog; -- an unqualified name never resolves into public
ALTER ROLE nabd_exchange SET search_path = consent, pg_catalog;
ALTER ROLE nabd_consent_owner SET statement_timeout = 0;
ALTER ROLE nabd_consent_owner SET idle_in_transaction_session_timeout = 0;
ALTER ROLE nabd_exchange SET statement_timeout = '5s';
ALTER ROLE nabd_exchange SET lock_timeout = '3s';
ALTER ROLE nabd_exchange SET idle_in_transaction_session_timeout = '15s';

DO $$
BEGIN
  -- CREATE: the consent Flyway creates the schema itself, as its owner
  EXECUTE format('GRANT CONNECT, CREATE ON DATABASE %I TO nabd_consent_owner', current_database());
  EXECUTE format('GRANT CONNECT ON DATABASE %I TO nabd_exchange', current_database());
END $$;
-- the consent roles never create objects in the tenant plane's schemas
REVOKE CREATE ON SCHEMA public FROM nabd_consent_owner, nabd_exchange;

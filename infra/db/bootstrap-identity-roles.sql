-- IDC-032 / ADR-08: the identity plane's own roles. Run ONCE per database (per region), AFTER bootstrap-roles.sql, as a superuser:
--   psql -v ON_ERROR_STOP=1 -v identity_owner_pw="$IDENTITY_OWNER_PW" -v identity_pw="$IDENTITY_PW" -d nabd -f infra/db/bootstrap-identity-roles.sql
-- Passwords come from the secret manager / CI secrets, never from this file. Safe to re-run (also rotates passwords).
--
--   nabd_identity_owner  owns the identity schema and every object in it; runs the identity Flyway (IdentityMigrateMain) only. NOBYPASSRLS.
--   nabd_identity        the identity plane's runtime role: DML through default privileges, owns nothing, NOBYPASSRLS.
-- Neither role is a member of (or granted anything on) the tenant plane, and nabd_app/nabd_reports get nothing on identity.
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_identity_owner') THEN
    CREATE ROLE nabd_identity_owner LOGIN NOSUPERUSER NOBYPASSRLS NOCREATEROLE;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_identity') THEN
    CREATE ROLE nabd_identity LOGIN NOSUPERUSER NOBYPASSRLS NOCREATEROLE;
  END IF;
END $$;

ALTER ROLE nabd_identity_owner PASSWORD :'identity_owner_pw';
ALTER ROLE nabd_identity PASSWORD :'identity_pw';
ALTER ROLE nabd_identity_owner SET search_path = identity, pg_catalog; -- IDC-032 S2: an unqualified name never resolves into public
ALTER ROLE nabd_identity SET search_path = identity, pg_catalog;
ALTER ROLE nabd_identity_owner SET statement_timeout = 0;
ALTER ROLE nabd_identity_owner SET idle_in_transaction_session_timeout = 0;
ALTER ROLE nabd_identity SET statement_timeout = '5s';
ALTER ROLE nabd_identity SET lock_timeout = '3s';
ALTER ROLE nabd_identity SET idle_in_transaction_session_timeout = '15s';

DO $$
BEGIN
  -- CREATE: the identity Flyway creates the schema itself, as its owner
  EXECUTE format('GRANT CONNECT, CREATE ON DATABASE %I TO nabd_identity_owner', current_database());
  EXECUTE format('GRANT CONNECT ON DATABASE %I TO nabd_identity', current_database());
END $$;
-- the identity roles never create objects in the tenant plane's schemas
REVOKE CREATE ON SCHEMA public FROM nabd_identity_owner, nabd_identity;

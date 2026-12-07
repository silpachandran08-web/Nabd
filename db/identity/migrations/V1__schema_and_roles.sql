SET lock_timeout = '5s';
-- IDC-032 (ADR-08): the identity schema. Flyway runs this as nabd_identity_owner (infra/db/bootstrap-identity-roles.sql), against its own
-- history table identity.flyway_schema_history. The runtime role nabd_identity gets DML only through the default privileges below, so every
-- later identity table is usable by it and by nothing else: nabd_app and nabd_reports hold no grant on this schema, ever.
-- Not in db/migrations: Flyway scans that folder recursively and the tenant plane's migrator must never run identity DDL.
CREATE SCHEMA IF NOT EXISTS identity AUTHORIZATION nabd_identity_owner;

REVOKE ALL ON SCHEMA identity FROM PUBLIC;
GRANT USAGE ON SCHEMA identity TO nabd_identity;

ALTER DEFAULT PRIVILEGES FOR ROLE nabd_identity_owner IN SCHEMA identity
  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO nabd_identity;
ALTER DEFAULT PRIVILEGES FOR ROLE nabd_identity_owner IN SCHEMA identity
  GRANT USAGE, SELECT ON SEQUENCES TO nabd_identity;
-- functions are service-only: no implicit EXECUTE for PUBLIC (and so none for nabd_app); each one is granted to nabd_identity explicitly
ALTER DEFAULT PRIVILEGES FOR ROLE nabd_identity_owner REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
-- belt and braces: if any grant to the tenant roles ever appeared on a future identity object, it is revoked by default
ALTER DEFAULT PRIVILEGES FOR ROLE nabd_identity_owner IN SCHEMA identity REVOKE ALL ON TABLES FROM nabd_app, nabd_reports;

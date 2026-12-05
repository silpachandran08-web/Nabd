SET lock_timeout = '5s';
-- migration-lint: allow MIG-001 CONCURRENTLY cannot run inside Flyway's transaction; one expression index on the audit_log parent (cascades to partitions)
-- PLT-040: the owner's audit screen. audit_exports holds one CSV of filtered audit/read events per export (ids and action
-- codes only, no names of patients, no clinical values), kept for one hour (expires_at) and cleared on the next export.
-- The expression index lets "everything that touched patient X" over 12 months use an index instead of scanning the tenant's
-- audit rows: the patient is the entity (entity_type 'patient') or named in the payload as patientId.
CREATE TABLE audit_exports (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  requested_by uuid NOT NULL,
  filters      jsonb NOT NULL,
  row_count    int NOT NULL CHECK (row_count BETWEEN 0 AND 10000),
  csv          text,
  created_at   timestamptz NOT NULL DEFAULT now(),
  expires_at   timestamptz NOT NULL
);
CREATE INDEX idx_audit_exports_tenant_created ON audit_exports (tenant_id, created_at DESC);
SELECT enforce_tenant_rls('audit_exports');

CREATE INDEX idx_audit_log_tenant_patient_ref ON audit_log (tenant_id, (COALESCE(after->>'patientId', before->>'patientId')), created_at DESC);
SELECT nabd_adopt_definer_functions();

SET lock_timeout = '5s';
-- ADM-047: a report export is answered with 202 and a link, not the file. The file is stored encrypted with the tenant key (same as the ADM-051
-- scheduled deliveries); the link is bound to the staff member who asked for it, ends after 15 minutes or 3 downloads, and every download is audited.
CREATE TABLE report_exports (
  id            uuid PRIMARY KEY,
  tenant_id     uuid NOT NULL REFERENCES tenants(id),
  report_id     text NOT NULL,
  format        text NOT NULL CHECK (format IN ('csv', 'xlsx', 'pdf')),
  file_name     text NOT NULL,
  content_type  text NOT NULL,
  row_count     integer NOT NULL CHECK (row_count >= 0),
  masked        boolean NOT NULL,
  requested_by  uuid NOT NULL REFERENCES staff(id),
  object_key    text NOT NULL,
  expires_at    timestamptz NOT NULL,
  max_downloads integer NOT NULL DEFAULT 3 CHECK (max_downloads > 0),
  downloads     integer NOT NULL DEFAULT 0 CHECK (downloads >= 0),
  created_at    timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT report_exports_cap CHECK (downloads <= max_downloads)
);
-- migration-lint: allow MIG-001 new empty table
CREATE INDEX idx_report_exports_expiry ON report_exports (tenant_id, expires_at);
SELECT enforce_tenant_rls('report_exports');

SET lock_timeout = '5s';
-- ACC-020: journey templates (ordered stations of one visit, e.g. sample collection -> consult -> pharmacy) and the two columns
-- that tie a queue leg to its template and position. stations is a jsonb array of { kind, name, departmentId, optional,
-- medianSeconds?, p80Seconds? }: ids, labels and owner-entered service-time figures only, no PHI. A re-save of a code is a new version.
CREATE TABLE journey_templates (
  id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id  uuid NOT NULL REFERENCES tenants(id),
  code       text NOT NULL,
  name       text NOT NULL,
  stations   jsonb NOT NULL CHECK (jsonb_typeof(stations) = 'array' AND jsonb_array_length(stations) BETWEEN 1 AND 8),
  version    int NOT NULL DEFAULT 1,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT uq_journey_templates_code UNIQUE (tenant_id, code, version)
);
SELECT enforce_tenant_rls('journey_templates');

ALTER TABLE queue_entries ADD COLUMN journey_template_id uuid NULL;
ALTER TABLE queue_entries ADD COLUMN station_seq int NULL CHECK (station_seq IS NULL OR station_seq >= 1);
ALTER TABLE queue_entries ADD CONSTRAINT fk_queue_entries_journey_template FOREIGN KEY (journey_template_id) REFERENCES journey_templates (id) NOT VALID;
-- migration-lint: allow MIG-001 queue_entries is small per tenant-day and the migrator runs before traffic; CONCURRENTLY hangs Flyway
CREATE INDEX idx_queue_entries_journey ON queue_entries (tenant_id, encounter_id, station_seq) WHERE journey_template_id IS NOT NULL;

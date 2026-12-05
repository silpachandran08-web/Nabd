SET lock_timeout = '5s';
-- PLT-060: a planned maintenance window an operator scheduled for a region or a set of clinics. Platform table (no tenant_id column,
-- like master.kill_switches): tenant_ids holds the clinics resolved when the window was scheduled, so a clinic can read its own
-- windows (WHERE app_tenant_id() = ANY(tenant_ids)) and nobody else's. Windows are never edited or deleted here; the only
-- later change is status. No PHI, no contact details.
CREATE TABLE master.maintenance_windows (
  id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  regions    text[] NOT NULL,
  tenant_ids uuid[] NOT NULL,
  starts_at  timestamptz NOT NULL,
  ends_at    timestamptz NOT NULL,
  reason     text NOT NULL CHECK (char_length(reason) BETWEEN 1 AND 500),
  status     text NOT NULL DEFAULT 'scheduled' CHECK (status IN ('scheduled', 'cancelled')),
  created_by uuid REFERENCES master.operators(id),
  created_at timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT maintenance_windows_span CHECK (ends_at > starts_at)
);
CREATE INDEX idx_maintenance_windows_starts ON master.maintenance_windows (starts_at DESC);
SELECT nabd_adopt_definer_functions();

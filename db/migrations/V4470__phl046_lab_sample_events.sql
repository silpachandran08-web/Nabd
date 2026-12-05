SET lock_timeout = '5s';
-- PHL-046: chain of custody for lab samples. Every status change of a sample is one append-only row; a collection centre's batch
-- travels under a transfer manifest; a rejected sample opens a recollection task for the collecting desk.

CREATE TABLE lab_sample_events (
  id           uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id    uuid NOT NULL REFERENCES tenants (id),
  sample_id    uuid NOT NULL REFERENCES lab_samples (id),
  from_status  text,
  to_status    text NOT NULL CHECK (to_status IN ('collected', 'in_transit', 'received', 'rejected', 'processed', 'stored', 'disposed')),
  actor_id     uuid REFERENCES staff (id),
  at           timestamptz NOT NULL DEFAULT clock_timestamp(),
  note         text CHECK (length(note) <= 500)
);
CREATE INDEX idx_lab_sample_events_sample ON lab_sample_events (tenant_id, sample_id, at);

-- samples collected before this story get their first event, so every timeline starts at 'collected'
INSERT INTO lab_sample_events (tenant_id, sample_id, from_status, to_status, actor_id, at)
SELECT tenant_id, id, NULL, 'collected', collected_by, collected_at FROM lab_samples;

CREATE OR REPLACE FUNCTION lab_sample_events_immutable() RETURNS trigger AS $$
BEGIN
  RAISE EXCEPTION 'lab_sample_events is append-only: % is not permitted', TG_OP
    USING ERRCODE = 'integrity_constraint_violation';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_lab_sample_events_no_update BEFORE UPDATE ON lab_sample_events
  FOR EACH ROW EXECUTE FUNCTION lab_sample_events_immutable();
CREATE TRIGGER trg_lab_sample_events_no_delete BEFORE DELETE ON lab_sample_events
  FOR EACH ROW EXECUTE FUNCTION lab_sample_events_immutable();
CREATE TRIGGER trg_lab_sample_events_no_truncate BEFORE TRUNCATE ON lab_sample_events
  FOR EACH STATEMENT EXECUTE FUNCTION lab_sample_events_immutable();
SELECT enforce_tenant_rls('lab_sample_events');

CREATE TABLE lab_transfer_manifests (
  id             uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  from_location  text NOT NULL CHECK (length(from_location) BETWEEN 1 AND 120),
  to_location    text CHECK (length(to_location) <= 120),
  sent_at        timestamptz NOT NULL DEFAULT now(),
  sent_by        uuid REFERENCES staff (id),
  received_at    timestamptz  -- set when every line of the manifest has been received
);
CREATE INDEX idx_lab_transfer_manifests_tenant ON lab_transfer_manifests (tenant_id, sent_at DESC);
SELECT enforce_tenant_rls('lab_transfer_manifests');

CREATE TABLE lab_transfer_manifest_lines (
  tenant_id    uuid NOT NULL REFERENCES tenants (id),
  manifest_id  uuid NOT NULL REFERENCES lab_transfer_manifests (id),
  sample_id    uuid NOT NULL REFERENCES lab_samples (id),
  PRIMARY KEY (manifest_id, sample_id)
);
CREATE INDEX idx_lab_manifest_lines_sample ON lab_transfer_manifest_lines (tenant_id, sample_id);
SELECT enforce_tenant_rls('lab_transfer_manifest_lines');

CREATE TABLE lab_recollection_tasks (
  id           uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id    uuid NOT NULL REFERENCES tenants (id),
  sample_id    uuid NOT NULL REFERENCES lab_samples (id),
  order_id     uuid NOT NULL REFERENCES lab_orders (id),
  reason       text NOT NULL CHECK (reason IN ('haemolysed', 'clotted', 'insufficient', 'mislabelled', 'other')),
  note         text CHECK (length(note) <= 500),
  status       text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'done')),
  created_by   uuid REFERENCES staff (id),
  created_at   timestamptz NOT NULL DEFAULT now(),
  resolved_at  timestamptz,
  UNIQUE (tenant_id, sample_id),  -- a repeated reject returns the same task
  CHECK ((status = 'done') = (resolved_at IS NOT NULL))
);
CREATE INDEX idx_lab_recollection_open ON lab_recollection_tasks (tenant_id, status, created_at);
SELECT enforce_tenant_rls('lab_recollection_tasks');

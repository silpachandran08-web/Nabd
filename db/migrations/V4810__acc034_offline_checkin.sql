SET lock_timeout = '5s';
-- ACC-034: a desk that was offline replays its check-ins. The provisional token (P-07) and the device that made it are kept on the
-- queue entry; one (device, provisional token) can make only one entry, so a replay can never mint a second token.
ALTER TABLE queue_entries
  ADD COLUMN provisional_token text NULL,
  ADD COLUMN offline_device_id text NULL,
  ADD COLUMN offline_created_at timestamptz NULL;
ALTER TABLE queue_entries ADD CONSTRAINT chk_queue_entries_offline_pair CHECK (
  (provisional_token IS NULL) = (offline_device_id IS NULL)) NOT VALID;
ALTER TABLE queue_entries VALIDATE CONSTRAINT chk_queue_entries_offline_pair;
-- migration-lint: allow MIG-001 the new columns are NULL on every existing row, so the partial index starts empty; CONCURRENTLY hangs Flyway
CREATE UNIQUE INDEX uq_queue_entries_offline_token ON queue_entries (tenant_id, offline_device_id, provisional_token)
  WHERE provisional_token IS NOT NULL;

-- one row per applied batch of a device's operation log: the same batch sent again is answered from here, not applied twice
CREATE TABLE offline_sync_batches (
  id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id   uuid NOT NULL REFERENCES tenants(id),
  device_id   text NOT NULL,
  batch_hash  text NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(),
  results     jsonb NOT NULL,
  CONSTRAINT uq_offline_sync_batches UNIQUE (tenant_id, device_id, batch_hash)
);
SELECT enforce_tenant_rls('offline_sync_batches');

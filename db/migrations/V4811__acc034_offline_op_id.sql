SET lock_timeout = '5s';
-- ACC-034 (QA-B BUG-5): a device's provisional counter restarts each clinic day, so (device, provisional token) is not an operation identity:
-- the next day's different patient with the same token was swallowed as a duplicate. The replayed op's id is kept on the entry and the
-- idempotency key becomes (tenant, device, provisional token, op id): the same op replayed is a duplicate, a colliding token is a new check-in.
ALTER TABLE queue_entries ADD COLUMN offline_op_id text NULL;
DROP INDEX IF EXISTS uq_queue_entries_offline_token;
-- migration-lint: allow MIG-001 offline_op_id is NULL on every existing row, so the partial index starts empty; CONCURRENTLY hangs Flyway
CREATE UNIQUE INDEX uq_queue_entries_offline_op ON queue_entries (tenant_id, offline_device_id, provisional_token, offline_op_id)
  WHERE offline_op_id IS NOT NULL;

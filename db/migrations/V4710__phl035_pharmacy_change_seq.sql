SET lock_timeout = '5s';
-- PHL-035: the offline counter syncs items, prices and tax inputs by delta on change_seq (OPS-006 mechanism, stock_batches already
-- has it). Expand only: nullable column, a BEFORE trigger, a partial index. Untouched rows stay NULL (read as 0): a full snapshot
-- includes them, a delta (sinceSeq > 0) never needs them.
ALTER TABLE charge_catalogue ADD COLUMN IF NOT EXISTS change_seq bigint;
ALTER TABLE pharmacy_item_profiles ADD COLUMN IF NOT EXISTS change_seq bigint;

DROP TRIGGER IF EXISTS trg_charge_catalogue_change_seq ON charge_catalogue;
CREATE TRIGGER trg_charge_catalogue_change_seq BEFORE INSERT OR UPDATE ON charge_catalogue
  FOR EACH ROW EXECUTE FUNCTION set_change_seq();
DROP TRIGGER IF EXISTS trg_pharmacy_item_profiles_change_seq ON pharmacy_item_profiles;
CREATE TRIGGER trg_pharmacy_item_profiles_change_seq BEFORE INSERT OR UPDATE ON pharmacy_item_profiles
  FOR EACH ROW EXECUTE FUNCTION set_change_seq();

CREATE INDEX IF NOT EXISTS idx_charge_catalogue_tenant_change_seq ON charge_catalogue (tenant_id, change_seq) WHERE change_seq IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_pharmacy_item_profiles_tenant_change_seq ON pharmacy_item_profiles (tenant_id, change_seq) WHERE change_seq IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_stock_batches_tenant_change_seq ON stock_batches (tenant_id, change_seq) WHERE change_seq IS NOT NULL;

-- migration-lint: allow MIG-001 partial indexes on small catalogue/stock tables, built once at deploy (our Flyway runs every file in a transaction, so CONCURRENTLY cannot be used)

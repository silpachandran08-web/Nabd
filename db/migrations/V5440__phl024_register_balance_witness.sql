SET lock_timeout = '5s';
-- PHL-024: controlled-drug register with a running balance and a witness on every movement (NDPS, SFDA, MOHAP/DHA, MOPH).
--   qty_delta       : the signed stock effect of the row (qty stays positive); running_balance = previous balance of the batch in this register + qty_delta
--   movement_reason : why the stock moved (write-off method and loss report reference, stock-take reason); free text, no patient data
--   prev_hash/row_hash : SHA-256 chain per (tenant, register_type) in seq order, so an edit made behind the application's back shows (the append-only triggers stay)
-- Rows written before this migration keep NULL in the new columns; the checks below are NOT VALID so they bind new rows only (MIG-002).
ALTER TABLE controlled_register_entries ADD COLUMN IF NOT EXISTS qty_delta int;
ALTER TABLE controlled_register_entries ADD COLUMN IF NOT EXISTS movement_reason text;
ALTER TABLE controlled_register_entries ADD COLUMN IF NOT EXISTS prev_hash text;
ALTER TABLE controlled_register_entries ADD COLUMN IF NOT EXISTS row_hash text;

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'controlled_register_entries_balance_witness_ck') THEN
    ALTER TABLE controlled_register_entries ADD CONSTRAINT controlled_register_entries_balance_witness_ck
      CHECK (register_type NOT IN ('IN_NDPS', 'SA_CONTROLLED', 'AE_CD', 'QA_CD') OR (running_balance IS NOT NULL AND witness_staff_id IS NOT NULL)) NOT VALID;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'controlled_register_entries_witness_differs_ck') THEN
    ALTER TABLE controlled_register_entries ADD CONSTRAINT controlled_register_entries_witness_differs_ck
      CHECK (witness_staff_id IS NULL OR witness_staff_id <> recorded_by) NOT VALID;
  END IF;
END $$;

-- The nightly reconciliation raises one flag per (register, item, batch) whose register balance differs from the batch on hand; it stays open until a person resolves it.
CREATE TABLE IF NOT EXISTS controlled_register_flags (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenants (id),
  register_type    text NOT NULL CHECK (register_type IN ('IN_H1', 'IN_X', 'IN_NDPS', 'SA_CONTROLLED', 'SA_SEMI_CONTROLLED', 'AE_CD', 'AE_SCD', 'QA_CD')),
  item_id          uuid NOT NULL REFERENCES charge_catalogue (id),
  batch_id         uuid NOT NULL REFERENCES stock_batches (id),
  register_balance int NOT NULL,
  on_hand          int NOT NULL,
  raised_at        timestamptz NOT NULL,
  resolved_at      timestamptz,
  resolved_by      uuid REFERENCES staff (id),
  resolution_note  text,
  CONSTRAINT controlled_register_flags_resolved_ck CHECK ((resolved_at IS NULL) = (resolved_by IS NULL))
);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE UNIQUE INDEX IF NOT EXISTS uq_controlled_register_flags_open ON controlled_register_flags (tenant_id, register_type, item_id, batch_id) WHERE resolved_at IS NULL;
SELECT enforce_tenant_rls('controlled_register_flags');


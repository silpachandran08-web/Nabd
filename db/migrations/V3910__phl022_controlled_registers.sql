SET lock_timeout = '5s';
-- PHL-022: the statutory controlled-drug registers (Schedule H1 first). One append-only row per issue/receipt/correction, written
-- in the same transaction as the dispense. Patient name and address are FieldCipher ciphertext (MF-20, AAD table+column+row id).
--   seq          : gapless per (tenant, register_type); taken from controlled_register_counters inside the writing transaction, so a rollback leaves no gap
--   retain_until : entry date + 3 years (set by the application from the clinic clock); the only DELETE allowed is after it, by the purge job (app.register_purge = on)
--   corrects_entry_id : a correction is a new row that points at the entry it corrects; the original is never touched
CREATE TABLE controlled_register_entries (
  id                   uuid PRIMARY KEY,
  tenant_id            uuid NOT NULL REFERENCES tenants (id),
  register_type        text NOT NULL CHECK (register_type IN ('IN_H1', 'IN_X', 'IN_NDPS', 'SA_CONTROLLED', 'SA_SEMI_CONTROLLED', 'AE_CD', 'AE_SCD', 'QA_CD')),
  seq                  bigint NOT NULL CHECK (seq > 0),
  entry_kind           text NOT NULL CHECK (entry_kind IN ('issue', 'receipt', 'adjustment', 'return_out', 'write_off', 'correction', 'void')),
  item_id              uuid NOT NULL REFERENCES charge_catalogue (id),
  batch_id             uuid REFERENCES stock_batches (id),
  qty                  int NOT NULL CHECK (qty > 0),
  running_balance      int,
  dispense_line_id     uuid,
  movement_id          uuid,
  invoice_id           uuid,
  patient_name_enc     bytea,
  patient_address_enc  bytea,
  prescriber_name      text,
  prescriber_reg_no    text,
  rx_ref               text,
  witness_staff_id     uuid REFERENCES staff (id),
  recorded_by          uuid NOT NULL REFERENCES staff (id),
  recorded_at          timestamptz NOT NULL,
  entry_date           date NOT NULL,
  corrects_entry_id    uuid REFERENCES controlled_register_entries (id),
  correction_field     text CHECK (correction_field IN ('patient_name', 'patient_address', 'prescriber_name', 'prescriber_reg_no', 'rx_ref', 'qty')),
  correction_reason    text,
  retain_until         date NOT NULL,
  CONSTRAINT controlled_register_entries_seq_uq UNIQUE (tenant_id, register_type, seq),
  CONSTRAINT controlled_register_entries_correction_ck CHECK ((entry_kind IN ('correction', 'void')) = (corrects_entry_id IS NOT NULL))
);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_controlled_register_entries_list ON controlled_register_entries (tenant_id, register_type, entry_date, seq);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE UNIQUE INDEX uq_controlled_register_entries_movement ON controlled_register_entries (tenant_id, movement_id) WHERE movement_id IS NOT NULL;
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_controlled_register_entries_corrects ON controlled_register_entries (tenant_id, corrects_entry_id) WHERE corrects_entry_id IS NOT NULL;
SELECT enforce_tenant_rls('controlled_register_entries');

CREATE TABLE controlled_register_counters (
  tenant_id     uuid NOT NULL REFERENCES tenants (id),
  register_type text NOT NULL,
  last_seq      bigint NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, register_type)
);
SELECT enforce_tenant_rls('controlled_register_counters');

CREATE OR REPLACE FUNCTION controlled_register_entries_immutable() RETURNS trigger AS $$
BEGIN
  -- the only way out is the retention purge: a row past retain_until, with the purge flag set by the archival job
  IF TG_OP = 'DELETE' AND OLD.retain_until < current_date AND current_setting('app.register_purge', true) = 'on' THEN
    RETURN OLD;
  END IF;
  RAISE EXCEPTION 'controlled_register_entries is append-only: % is not permitted', TG_OP;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_controlled_register_entries_no_update ON controlled_register_entries;
CREATE TRIGGER trg_controlled_register_entries_no_update BEFORE UPDATE ON controlled_register_entries
  FOR EACH ROW EXECUTE FUNCTION controlled_register_entries_immutable();
DROP TRIGGER IF EXISTS trg_controlled_register_entries_no_delete ON controlled_register_entries;
CREATE TRIGGER trg_controlled_register_entries_no_delete BEFORE DELETE ON controlled_register_entries
  FOR EACH ROW WHEN (NOT (COALESCE(current_setting('app.tenant_erasure', true), '') <> '' AND nabd_tenant_erasure_caller())) EXECUTE FUNCTION controlled_register_entries_immutable();
DROP TRIGGER IF EXISTS trg_controlled_register_entries_no_truncate ON controlled_register_entries;
CREATE TRIGGER trg_controlled_register_entries_no_truncate BEFORE TRUNCATE ON controlled_register_entries
  FOR EACH STATEMENT EXECUTE FUNCTION controlled_register_entries_immutable();

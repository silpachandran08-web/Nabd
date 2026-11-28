SET lock_timeout = '5s';
-- PHL-014: one action dispenses an e-Rx into a pre-filled bill. V2901 (PHL-018) made `dispenses` a lightweight checkout record;
-- this makes it the dispense header (who prescribed, who dispensed, which prescription and worklist entry, status) and adds
-- one dispense_lines row per batch leg (FEFO) so a recall can find the patients of a batch. Additive: existing rows are
-- back-filled (dispensed_by = created_by, dispensed_at = created_at), the old jsonb `lines` stays for the PHL-018 path.
ALTER TABLE dispenses ALTER COLUMN id SET DEFAULT uuid_v7();
ALTER TABLE dispenses ADD COLUMN prescription_id   uuid,
                      ADD COLUMN worklist_entry_id uuid,
                      ADD COLUMN patient_id        uuid,
                      ADD COLUMN customer_ref      text,
                      ADD COLUMN prescriber_name   text,
                      ADD COLUMN prescriber_reg_no text,
                      ADD COLUMN dispensed_by      uuid REFERENCES staff (id),
                      ADD COLUMN verified_by       uuid REFERENCES staff (id),
                      ADD COLUMN status            text NOT NULL DEFAULT 'dispensed' CHECK (status IN ('dispensed', 'partially_dispensed', 'reversed')),
                      ADD COLUMN dispensed_at      timestamptz NOT NULL DEFAULT now();
UPDATE dispenses SET dispensed_by = created_by, dispensed_at = created_at;
ALTER TABLE dispenses ADD CONSTRAINT dispenses_dispensed_by_nn CHECK (dispensed_by IS NOT NULL) NOT VALID;
ALTER TABLE dispenses VALIDATE CONSTRAINT dispenses_dispensed_by_nn;
ALTER TABLE dispenses ALTER COLUMN dispensed_by SET NOT NULL;
ALTER TABLE dispenses DROP CONSTRAINT dispenses_dispensed_by_nn;
ALTER TABLE dispenses DROP CONSTRAINT dispenses_source_check;
ALTER TABLE dispenses ADD CONSTRAINT dispenses_source_check CHECK (source IN ('nabd_rx', 'network_rx', 'paper_rx', 'wasfaty', 'otc')) NOT VALID;
ALTER TABLE dispenses VALIDATE CONSTRAINT dispenses_source_check;
-- migration-lint: allow MIG-001 dispenses is a small per-clinic table and CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_dispenses_patient ON dispenses (tenant_id, patient_id, dispensed_at DESC);

CREATE TABLE dispense_lines (
  id                       uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id                uuid NOT NULL REFERENCES tenants (id),
  dispense_id              uuid NOT NULL REFERENCES dispenses (id),
  prescription_item_id     uuid,
  item_id                  uuid NOT NULL REFERENCES charge_catalogue (id),
  batch_id                 uuid NOT NULL REFERENCES stock_batches (id),
  qty                      int NOT NULL CHECK (qty > 0),
  schedule_class_snapshot  text,
  substituted_from_item_id uuid REFERENCES charge_catalogue (id),
  substitution_reason      text,
  fefo_override_reason     text,
  invoice_line_id          uuid
);
CREATE INDEX idx_dispense_lines_rx_item ON dispense_lines (tenant_id, prescription_item_id);
CREATE INDEX idx_dispense_lines_dispense ON dispense_lines (tenant_id, dispense_id);
SELECT enforce_tenant_rls('dispense_lines');

-- Per prescription line: what was prescribed, what the (non-reversed) dispenses took, what is left. security_invoker keeps RLS on.
CREATE VIEW rx_fill_status WITH (security_invoker = true) AS
SELECT pi.tenant_id, pi.id AS prescription_item_id, pi.quantity AS qty_prescribed,
       COALESCE(SUM(dl.qty) FILTER (WHERE d.status <> 'reversed'), 0) AS dispensed,
       GREATEST(pi.quantity - COALESCE(SUM(dl.qty) FILTER (WHERE d.status <> 'reversed'), 0), 0) AS remaining
FROM prescription_items pi
LEFT JOIN dispense_lines dl ON dl.tenant_id = pi.tenant_id AND dl.prescription_item_id = pi.id
LEFT JOIN dispenses d ON d.tenant_id = dl.tenant_id AND d.id = dl.dispense_id
GROUP BY pi.tenant_id, pi.id, pi.quantity;

SET lock_timeout = '5s';
-- PHL-037: a bill that syncs from a counter device and stands, but disagrees with the server (stock oversold, price changed, expired batch
-- picked, Rx-only item without a valid link, Rx already fully dispensed elsewhere), lands here for a pharmacist to review. Nothing about the
-- paid invoice is changed: the row only records what differed, how serious it is and who resolved it, with what note.
CREATE TABLE sync_conflicts (
  id            uuid PRIMARY KEY DEFAULT uuid_v7(),
  seq           bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id     uuid NOT NULL REFERENCES tenants(id),
  invoice_id    uuid NOT NULL REFERENCES invoices(id),
  client_id     uuid NOT NULL,
  type          text NOT NULL,
  severity      text NOT NULL,
  details       jsonb NOT NULL DEFAULT '{}'::jsonb,
  status        text NOT NULL DEFAULT 'open',
  raised_at     timestamptz NOT NULL DEFAULT now(),
  due_at        timestamptz,
  resolved_by   uuid REFERENCES staff(id),
  resolved_at   timestamptz,
  resolution    text,
  resolution_note text
);
ALTER TABLE sync_conflicts ADD CONSTRAINT sync_conflicts_type_chk
  CHECK (type IN ('oversold','price_changed','expired_batch','rx_unlinked','rx_already_dispensed')) NOT VALID;
ALTER TABLE sync_conflicts ADD CONSTRAINT sync_conflicts_severity_chk CHECK (severity IN ('high','medium','low')) NOT VALID;
ALTER TABLE sync_conflicts ADD CONSTRAINT sync_conflicts_status_chk CHECK (status IN ('open','resolved')) NOT VALID;
ALTER TABLE sync_conflicts ADD CONSTRAINT sync_conflicts_resolved_chk
  CHECK (status = 'open' OR (resolved_by IS NOT NULL AND resolved_at IS NOT NULL AND resolution IS NOT NULL AND btrim(resolution_note) <> '')) NOT VALID;
-- one conflict per type per bill: a replayed or retried sync never raises it twice
CREATE UNIQUE INDEX uq_sync_conflicts_invoice_type ON sync_conflicts (tenant_id, invoice_id, type);
CREATE INDEX idx_sync_conflicts_open ON sync_conflicts (tenant_id, status, seq DESC);
SELECT enforce_tenant_rls('sync_conflicts');

-- An Rx-only item sold offline without a valid prescription link cannot be un-sold: the sync stands, the line is marked here and the
-- sync_conflicts row (rx_unlinked, high, attest within 24 h) is the review. Only the offline sync writes true; every other path still needs a link.
ALTER TABLE invoice_line_items ADD COLUMN IF NOT EXISTS rx_unlinked_offline boolean NOT NULL DEFAULT false;
ALTER TABLE invoice_line_items DROP CONSTRAINT IF EXISTS invoice_line_items_rx_linked;
ALTER TABLE invoice_line_items ADD CONSTRAINT invoice_line_items_rx_linked
  CHECK (NOT is_rx OR prescription_item_id IS NOT NULL OR paper_rx_line_id IS NOT NULL OR rx_unlinked_offline) NOT VALID;
DO $$
BEGIN
  ALTER TABLE invoice_line_items VALIDATE CONSTRAINT invoice_line_items_rx_linked;
EXCEPTION WHEN check_violation THEN
  RAISE NOTICE 'PHL-037: historical unlinked Rx lines exist; invoice_line_items_rx_linked left NOT VALID for CSO review';
END $$;
SELECT nabd_adopt_definer_functions();

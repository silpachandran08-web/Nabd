SET lock_timeout = '5s';
-- PHL-027: a delivery is received against its purchase order. A receipt line points at the PO line it fills (po_line_id), records the
-- units that arrived damaged (they go into a quarantined batch, never saleable stock; damaged_batch_id) and the rate difference
-- against the PO rate (rate_variance = received rate - PO rate, rate_variance_pct = that as a percentage of the PO rate; NULL when the
-- PO rate is 0). Expand only: existing receipts keep NULL / 0.
-- migration-lint: allow MIG-001 goods_receipt_lines is small and written by one screen; CONCURRENTLY cannot run in the Flyway transaction
ALTER TABLE goods_receipt_lines
  ADD COLUMN po_line_id         uuid REFERENCES purchase_order_lines (id),
  ADD COLUMN damaged_qty        int NOT NULL DEFAULT 0 CHECK (damaged_qty >= 0),
  ADD COLUMN damaged_batch_id   uuid,
  ADD COLUMN rate_variance      numeric(12, 2),
  ADD COLUMN rate_variance_pct  numeric(8, 2);
CREATE INDEX idx_goods_receipt_lines_po_line ON goods_receipt_lines (tenant_id, po_line_id) WHERE po_line_id IS NOT NULL;

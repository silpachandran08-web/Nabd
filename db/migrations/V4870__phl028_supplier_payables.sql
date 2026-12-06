SET lock_timeout = '5s';
-- PHL-028: what the pharmacy owes each supplier. A goods receipt is the supplier's bill; the supplier's own invoice total is
-- recorded on it and matched against the receipt's subtotal (match_status), a payment is allocated to bills, and posted supplier
-- returns (PHL-009 debit notes) offset the balance. Expand only. payables_tolerance_pct: the largest difference between the
-- supplier's invoice and the receipt that is still 'matched' (1% unless the owner decides otherwise, see DECISIONS_PENDING).
ALTER TABLE goods_receipts
  ADD COLUMN bill_total        numeric(14,2) CHECK (bill_total >= 0),
  ADD COLUMN bill_variance_pct numeric(8,2),
  ADD COLUMN match_status      text NOT NULL DEFAULT 'pending' CHECK (match_status IN ('matched', 'mismatch', 'pending')),
  ADD COLUMN due_date          date;
CREATE INDEX idx_goods_receipts_supplier_bills ON goods_receipts (tenant_id, supplier_id, bill_date) WHERE supplier_id IS NOT NULL;

ALTER TABLE pharmacy_settings
  ADD COLUMN payables_tolerance_pct numeric(5,2) NOT NULL DEFAULT 1.00 CHECK (payables_tolerance_pct BETWEEN 0 AND 100);

CREATE TABLE supplier_payments (
  id          uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id   uuid NOT NULL REFERENCES tenants (id),
  supplier_id uuid NOT NULL REFERENCES suppliers (id),
  amount      numeric(14,2) NOT NULL CHECK (amount > 0),
  method      text NOT NULL CHECK (method IN ('cash', 'bank', 'upi', 'cheque')),
  reference   text CHECK (length(reference) <= 100),
  paid_at     timestamptz NOT NULL DEFAULT now(),
  recorded_by uuid NOT NULL REFERENCES staff (id)
);
CREATE INDEX idx_supplier_payments_supplier ON supplier_payments (tenant_id, supplier_id, paid_at);
SELECT enforce_tenant_rls('supplier_payments');

-- A payment may allocate less than its amount (the rest is paid on account and offsets the oldest bills).
CREATE TABLE supplier_payment_allocations (
  id         uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id  uuid NOT NULL REFERENCES tenants (id),
  payment_id uuid NOT NULL REFERENCES supplier_payments (id),
  receipt_id uuid NOT NULL REFERENCES goods_receipts (id),
  amount     numeric(14,2) NOT NULL CHECK (amount > 0),
  UNIQUE (payment_id, receipt_id)
);
CREATE INDEX idx_supplier_payment_allocations_receipt ON supplier_payment_allocations (tenant_id, receipt_id);
SELECT enforce_tenant_rls('supplier_payment_allocations');

-- migration-lint: allow MIG-001 goods_receipts is small per clinic and the index is partial (our Flyway runs every file in a transaction, so CONCURRENTLY cannot be used)

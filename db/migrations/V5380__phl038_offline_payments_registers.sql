SET lock_timeout = '5s';
-- PHL-038: an offline bill takes only money it can stand behind. Cash is a normal payment row. "UPI - verify later" is NOT a payment yet:
-- it is a pending claim in its own table, so invoices.paid, the dues list, day close and every report that sums invoice_payments never count it
-- until a real payment row is recorded against the invoice. (The story text asks for new columns on invoice_payments; a separate table keeps
-- the existing SUM(amount) invariants and the paid-equals-sum trigger intact. Decision logged as D-PHL038-1.)
CREATE TABLE invoice_pending_payments (
  id           uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  invoice_id   uuid NOT NULL REFERENCES invoices(id),
  method       text NOT NULL DEFAULT 'upi_unverified',
  amount       numeric(12,2) NOT NULL,
  external_ref text NOT NULL,
  status       text NOT NULL DEFAULT 'pending',
  recorded_by  uuid NOT NULL REFERENCES staff(id),
  recorded_at  timestamptz NOT NULL DEFAULT now(),
  resolved_at  timestamptz,
  payment_id   uuid REFERENCES invoice_payments(id)
);
ALTER TABLE invoice_pending_payments ADD CONSTRAINT invoice_pending_payments_method_chk CHECK (method = 'upi_unverified') NOT VALID;
ALTER TABLE invoice_pending_payments ADD CONSTRAINT invoice_pending_payments_amount_chk CHECK (amount > 0) NOT VALID;
ALTER TABLE invoice_pending_payments ADD CONSTRAINT invoice_pending_payments_ref_chk CHECK (btrim(external_ref) <> '') NOT VALID;
ALTER TABLE invoice_pending_payments ADD CONSTRAINT invoice_pending_payments_status_chk CHECK (status IN ('pending','confirmed','rejected')) NOT VALID;
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_invoice_pending_payments_invoice ON invoice_pending_payments (tenant_id, invoice_id);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_invoice_pending_payments_open ON invoice_pending_payments (tenant_id, recorded_at) WHERE status = 'pending';
SELECT enforce_tenant_rls('invoice_pending_payments');

-- A statutory register row written at sync time for a sale made offline keeps the sale time and says it was recorded late. The table is
-- append-only (triggers refuse UPDATE/DELETE): nothing existing changes, a late row is a new row with its own gapless sl no.
ALTER TABLE controlled_register_entries ADD COLUMN IF NOT EXISTS recorded_late boolean NOT NULL DEFAULT false;
ALTER TABLE controlled_register_entries ADD COLUMN IF NOT EXISTS occurred_at timestamptz;
SELECT nabd_adopt_definer_functions();

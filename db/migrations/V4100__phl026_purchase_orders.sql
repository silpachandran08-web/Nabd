SET lock_timeout = '5s';
-- PHL-026: purchase order number (per tenant per financial year), rates and total, maker-checker approval, send, receipt tracking.
-- Rows made by PHL-025 before this keep a NULL number; the unique index only covers numbered POs.
-- migration-lint: allow MIG-001 purchase_orders is small and written by one screen; CONCURRENTLY cannot run in the Flyway transaction

ALTER TABLE purchase_orders DROP CONSTRAINT purchase_orders_status_check;
ALTER TABLE purchase_orders
  ADD CONSTRAINT purchase_orders_status_check
    CHECK (status IN ('draft', 'approved', 'sent', 'partially_received', 'received', 'cancelled')) NOT VALID,
  ADD COLUMN po_number       text CHECK (length(po_number) <= 40),
  ADD COLUMN fin_year        text,
  ADD COLUMN total_amount    numeric(14, 2) NOT NULL DEFAULT 0 CHECK (total_amount >= 0),
  ADD COLUMN note            text CHECK (length(note) <= 500),
  ADD COLUMN approved_by     uuid REFERENCES staff (id),
  ADD COLUMN approved_at     timestamptz,
  ADD COLUMN sent_by         uuid REFERENCES staff (id),
  ADD COLUMN sent_at         timestamptz,
  ADD COLUMN sent_channel    text CHECK (sent_channel IN ('whatsapp', 'email')),
  ADD COLUMN view_token_hash text,
  ADD COLUMN view_expires_at timestamptz,
  ADD COLUMN cancelled_by    uuid REFERENCES staff (id),
  ADD COLUMN cancelled_at    timestamptz,
  ADD COLUMN updated_at      timestamptz NOT NULL DEFAULT now();
ALTER TABLE purchase_orders VALIDATE CONSTRAINT purchase_orders_status_check;
CREATE UNIQUE INDEX uq_purchase_orders_number ON purchase_orders (tenant_id, po_number) WHERE po_number IS NOT NULL;
CREATE UNIQUE INDEX uq_purchase_orders_view_token ON purchase_orders (view_token_hash) WHERE view_token_hash IS NOT NULL;
DROP INDEX idx_purchase_orders_open;
CREATE INDEX idx_purchase_orders_open ON purchase_orders (tenant_id, status) WHERE status IN ('draft', 'approved', 'sent', 'partially_received');
CREATE INDEX idx_purchase_orders_list ON purchase_orders (tenant_id, created_at DESC);

ALTER TABLE purchase_order_lines
  ADD COLUMN rate         numeric(12, 2) NOT NULL DEFAULT 0 CHECK (rate >= 0),
  ADD COLUMN received_qty int NOT NULL DEFAULT 0 CHECK (received_qty >= 0);

-- One counter row per tenant per financial year; the number is taken with a row-locked UPSERT, so two concurrent creates cannot share one.
CREATE TABLE purchase_order_counters (
  tenant_id uuid NOT NULL REFERENCES tenants (id),
  fin_year  text NOT NULL,
  last_seq  int NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, fin_year)
);
SELECT enforce_tenant_rls('purchase_order_counters');

-- A PO whose total is at or above this needs a second person's approval before it is sent. NULL = never (every PO may be sent unapproved).
ALTER TABLE pharmacy_settings
  ADD COLUMN po_approval_threshold numeric(14, 2) DEFAULT 50000 CHECK (po_approval_threshold >= 0);

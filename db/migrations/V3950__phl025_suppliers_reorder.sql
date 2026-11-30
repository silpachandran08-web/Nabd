SET lock_timeout = '5s';
-- PHL-025: supplier master, the item's preferred supplier, a per-day sales rollup and draft purchase orders.
-- Reorder suggestion = max(0, reorder_level + velocity x lead_time - on_hand - on_order), rounded up to the supplier pack,
-- velocity = 30-day units out / 30, read from pharmacy_item_daily_sales (kept by DailySalesProjector), not from movements.

CREATE TABLE suppliers (
  id                 uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id          uuid NOT NULL REFERENCES tenants (id),
  name               text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 200),
  gstin              text CHECK (length(gstin) <= 20),           -- IN
  vat_no             text CHECK (length(vat_no) <= 20),          -- KSA
  drug_licence       text CHECK (length(drug_licence) <= 60),
  phone              text CHECK (length(phone) <= 30),
  email              text CHECK (length(email) <= 200),
  payment_terms_days int NOT NULL DEFAULT 30 CHECK (payment_terms_days BETWEEN 0 AND 365),
  lead_time_days     int NOT NULL DEFAULT 2 CHECK (lead_time_days BETWEEN 0 AND 90),
  active             boolean NOT NULL DEFAULT true,
  created_at         timestamptz NOT NULL DEFAULT now(),
  updated_at         timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_suppliers_name ON suppliers (tenant_id, lower(btrim(name)));
SELECT enforce_tenant_rls('suppliers');

-- NULL = no preferred supplier (the item is listed under "No supplier"); pack NULL = 1; lead time NULL = the supplier's.
ALTER TABLE pharmacy_item_profiles
  ADD COLUMN preferred_supplier_id uuid REFERENCES suppliers (id),
  ADD COLUMN supplier_pack_size int CHECK (supplier_pack_size > 0),
  ADD COLUMN lead_time_days int CHECK (lead_time_days BETWEEN 0 AND 90);

-- Units out per clinic day (dispense + counter sale, net of returns in); negative on a day that only reverses an earlier sale,
-- so the 30-day sum nets it out (the reader floors the sum at 0). Recomputed from pharmacy_stock_movements per event,
-- so replays write the same number.
CREATE TABLE pharmacy_item_daily_sales (
  tenant_id  uuid NOT NULL REFERENCES tenants (id),
  day        date NOT NULL,
  item_id    uuid NOT NULL REFERENCES charge_catalogue (id),
  qty_out    int NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, day, item_id)
);
SELECT enforce_tenant_rls('pharmacy_item_daily_sales');

-- Draft purchase orders. Supplier tax/licence/terms are snapshotted so a later supplier edit does not rewrite a sent PO.
CREATE TABLE purchase_orders (
  id                 uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id          uuid NOT NULL REFERENCES tenants (id),
  supplier_id        uuid NOT NULL REFERENCES suppliers (id),
  supplier_name      text NOT NULL,
  gstin              text,
  vat_no             text,
  drug_licence       text,
  payment_terms_days int NOT NULL,
  status             text NOT NULL DEFAULT 'draft' CHECK (status IN ('draft', 'sent', 'received', 'cancelled')),
  line_count         int NOT NULL CHECK (line_count > 0),
  created_by         uuid NOT NULL REFERENCES staff (id),
  created_at         timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_purchase_orders_open ON purchase_orders (tenant_id, status) WHERE status IN ('draft', 'sent');
SELECT enforce_tenant_rls('purchase_orders');

CREATE TABLE purchase_order_lines (
  id            uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id     uuid NOT NULL REFERENCES tenants (id),
  po_id         uuid NOT NULL REFERENCES purchase_orders (id),
  line_order    int NOT NULL,
  item_id       uuid NOT NULL REFERENCES charge_catalogue (id),
  qty           int NOT NULL CHECK (qty > 0),
  suggested_qty int CHECK (suggested_qty >= 0),
  UNIQUE (po_id, line_order)
);
CREATE INDEX idx_purchase_order_lines_item ON purchase_order_lines (tenant_id, item_id);
SELECT enforce_tenant_rls('purchase_order_lines');

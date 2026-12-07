SET lock_timeout = '5s';
-- PHL-030: per clinic day and item, what the pharmacy sold, at what net price and cost, what came back and what was written off.
-- Kept by DailySalesProjector (recomputed from the immutable pharmacy_stock_movements per pharmacy.stock.batch_changed.v1, so a replay
-- writes the same row). Reports read this table, never the OLTP movement log. Money is exact: net_sales and cogs are summed
-- (-delta x price) and (-delta x batch purchase rate) over dispense/sale/restock/return_in, so returns net out; write_offs is the cost of
-- written-off units. Units that came back are `returns`. The price is the invoice line's unit price (before tax), else the catalogue base amount.
CREATE TABLE pharmacy_daily_rollups (
  tenant_id  uuid NOT NULL REFERENCES tenants (id),
  day        date NOT NULL,
  item_id    uuid NOT NULL REFERENCES charge_catalogue (id),
  qty_sold   integer NOT NULL,
  net_sales  numeric(14,2) NOT NULL,
  cogs       numeric(14,4) NOT NULL,
  returns    integer NOT NULL,
  write_offs numeric(14,4) NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, day, item_id)
);
SELECT enforce_tenant_rls('pharmacy_daily_rollups');

-- History: one row per tenant clinic day and item that had a movement (clinic day = the tenant's timezone, as ClinicClock).
INSERT INTO pharmacy_daily_rollups (tenant_id, day, item_id, qty_sold, net_sales, cogs, returns, write_offs)
SELECT m.tenant_id, (m.occurred_at AT TIME ZONE COALESCE(t.timezone, 'UTC'))::date, m.item_id,
       COALESCE(SUM(-m.delta) FILTER (WHERE m.kind IN ('dispense', 'sale', 'restock', 'return_in')), 0),
       COALESCE(SUM(-m.delta * COALESCE((SELECT li.unit_price FROM invoice_line_items li WHERE li.invoice_id = m.invoice_id AND li.charge_code = c.code LIMIT 1), c.base_amount))
                FILTER (WHERE m.kind IN ('dispense', 'sale', 'restock', 'return_in')), 0),
       COALESCE(SUM(-m.delta * COALESCE(b.purchase_rate, 0)) FILTER (WHERE m.kind IN ('dispense', 'sale', 'restock', 'return_in')), 0),
       COALESCE(SUM(m.delta) FILTER (WHERE m.kind IN ('restock', 'return_in')), 0),
       COALESCE(SUM(-m.delta * COALESCE(b.purchase_rate, 0)) FILTER (WHERE m.kind = 'write_off'), 0)
  FROM pharmacy_stock_movements m
  JOIN tenants t ON t.id = m.tenant_id
  JOIN charge_catalogue c ON c.id = m.item_id
  LEFT JOIN stock_batches b ON b.id = m.batch_id
 WHERE m.kind IN ('dispense', 'sale', 'restock', 'return_in', 'write_off')
 GROUP BY m.tenant_id, (m.occurred_at AT TIME ZONE COALESCE(t.timezone, 'UTC'))::date, m.item_id
ON CONFLICT (tenant_id, day, item_id) DO NOTHING;

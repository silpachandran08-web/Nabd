SET lock_timeout = '5s';
-- PHL-036: bills made offline sync exactly once. One receipt row per client-generated bill id (UUID v7 made on the device) is the
-- server-side dedupe: the insert is the claim, so a replayed batch finds the row and returns the original invoice instead of billing again.
-- The provisional number PH-OFF-<device>-<seq> is unique per clinic and device, so two devices at one counter never collide.
-- invoices gets the three offline facts; the final gapless invoice number is still allocated from the clinic's series at sync time.
ALTER TABLE invoices ADD COLUMN IF NOT EXISTS provisional_no text;
ALTER TABLE invoices ADD COLUMN IF NOT EXISTS created_offline_at timestamptz;
ALTER TABLE invoices ADD COLUMN IF NOT EXISTS device_id text;

CREATE TABLE offline_bill_receipts (
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  client_id      uuid NOT NULL,
  device_id      text NOT NULL,
  provisional_no text NOT NULL,
  invoice_id     uuid NOT NULL REFERENCES invoices(id),
  status         text NOT NULL DEFAULT 'synced' CHECK (status IN ('synced')),
  created_offline_at timestamptz NOT NULL,
  received_at    timestamptz NOT NULL DEFAULT now(),
  received_by    uuid,
  PRIMARY KEY (tenant_id, client_id)
);
CREATE UNIQUE INDEX uq_offline_bill_receipts_provisional ON offline_bill_receipts (tenant_id, device_id, provisional_no);
CREATE INDEX idx_offline_bill_receipts_invoice ON offline_bill_receipts (invoice_id);
SELECT enforce_tenant_rls('offline_bill_receipts');
SELECT nabd_adopt_definer_functions();

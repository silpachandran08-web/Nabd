SET lock_timeout = '5s';
-- PHL-057: the referring-doctor register the lab front desk types into at a walk-in. A name typed once is found again (same name
-- ignoring case and spacing) or created; a registration number, when given, is the stronger key. The two partial unique indexes
-- make "match or create" race-safe (INSERT .. ON CONFLICT DO NOTHING, then read back) without a lock.
-- lab_orders.invoice_id: the invoice a walk-in bills at the desk (null for consult orders, which bill through the visit). The
-- invoice lives in billing, so the column carries no foreign key (no cross-module SQL).
CREATE TABLE IF NOT EXISTS lab_referring_doctors (
  id         uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id  uuid NOT NULL REFERENCES tenants (id),
  name       text NOT NULL CHECK (length(name) BETWEEN 2 AND 120),
  name_key   text NOT NULL CHECK (length(name_key) BETWEEN 2 AND 120),
  reg_no     text CHECK (length(reg_no) BETWEEN 2 AND 40),
  created_by uuid REFERENCES staff (id),
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_lab_referrers_name ON lab_referring_doctors (tenant_id, name_key) WHERE reg_no IS NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uq_lab_referrers_reg ON lab_referring_doctors (tenant_id, reg_no) WHERE reg_no IS NOT NULL;
SELECT enforce_tenant_rls('lab_referring_doctors');

ALTER TABLE lab_orders ADD COLUMN IF NOT EXISTS invoice_id uuid;
DO $$ BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'lab_orders_referring_doctor_fk') THEN
    ALTER TABLE lab_orders ADD CONSTRAINT lab_orders_referring_doctor_fk
      FOREIGN KEY (referring_doctor_id) REFERENCES lab_referring_doctors (id) NOT VALID;
  END IF;
END $$;

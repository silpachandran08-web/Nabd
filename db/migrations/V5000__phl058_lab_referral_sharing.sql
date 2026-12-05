SET lock_timeout = '5s';
-- PHL-058: a referring doctor gets their patients' released lab reports as a secure link, and the lab sees referral volumes.
-- lab_orders.share_with_referrer: the patient's consent, asked at registration; default false, so nothing is shared unless it was said yes to.
-- lab_referring_doctors.share_reports: the lab switches sharing on per doctor (default off); email/phone say where the link goes.
-- lab_referrer_shares: one row per released report version sent to a referrer. Only the link token's hash is stored; the link is
-- revoked when a newer version supersedes the report and ends at expires_at. opened_at/open_count log the opens (T-180).
ALTER TABLE lab_orders ADD COLUMN IF NOT EXISTS share_with_referrer boolean NOT NULL DEFAULT false;
ALTER TABLE lab_referring_doctors ADD COLUMN IF NOT EXISTS share_reports boolean NOT NULL DEFAULT false;
ALTER TABLE lab_referring_doctors ADD COLUMN IF NOT EXISTS email text CHECK (length(email) BETWEEN 3 AND 160);
ALTER TABLE lab_referring_doctors ADD COLUMN IF NOT EXISTS phone text CHECK (length(phone) BETWEEN 7 AND 20);

CREATE TABLE IF NOT EXISTS lab_referrer_shares (
  id                   uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id            uuid NOT NULL REFERENCES tenants (id),
  report_id            uuid NOT NULL REFERENCES lab_reports (id),
  order_id             uuid NOT NULL REFERENCES lab_orders (id),
  referring_doctor_id  uuid NOT NULL REFERENCES lab_referring_doctors (id),
  token_hash           text NOT NULL,
  channel              text NOT NULL CHECK (channel IN ('whatsapp', 'email')),
  expires_at           timestamptz NOT NULL,
  revoked_at           timestamptz,
  opened_at            timestamptz,
  open_count           int NOT NULL DEFAULT 0 CHECK (open_count >= 0),
  created_at           timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, report_id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_lab_referrer_shares_token ON lab_referrer_shares (tenant_id, token_hash);
CREATE INDEX IF NOT EXISTS idx_lab_referrer_shares_order ON lab_referrer_shares (tenant_id, order_id) WHERE revoked_at IS NULL;
SELECT enforce_tenant_rls('lab_referrer_shares');

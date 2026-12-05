SET lock_timeout = '5s';
-- COM-009: one row per OTP the gateway accepted, only to rate-limit per number (doc01 s6 OTP pumping). No code and no number are stored:
-- phone_hash is the same FieldCrypto HMAC as outbound_messages.to_hash. Retention 7 days (purged by OtpService on each send).
-- tenant_id is NULL for staff login (Core's OTP port carries no tenant); RLS therefore admits NULL rows, like channel_reachability.
CREATE TABLE otp_send_log (
  id        uuid PRIMARY KEY,
  phone_hash bytea NOT NULL,
  purpose   text NOT NULL CHECK (purpose IN ('staff_login','patient_link','patient_reverify')),
  tenant_id uuid,
  sent_at   timestamptz NOT NULL DEFAULT now(),
  channel   text NOT NULL DEFAULT 'whatsapp'
);
CREATE INDEX idx_otp_send_log_phone ON otp_send_log (phone_hash, sent_at);
ALTER TABLE otp_send_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE otp_send_log FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON otp_send_log
  USING (tenant_id IS NULL OR tenant_id = current_setting('app.tenant_id', true)::uuid)
  WITH CHECK (tenant_id IS NULL OR tenant_id = current_setting('app.tenant_id', true)::uuid);

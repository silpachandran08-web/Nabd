SET lock_timeout = '5s';
-- ADM-051: scheduled report delivery. The owner schedules a library report (ADM-047) daily, weekly or monthly at a clinic-local
-- time; next_run_at is that time as an instant (the worker's only filter). recipients holds staff ids (WhatsApp) and external
-- addresses (email) as FieldCipher ciphertext, never plain. A facility is its own tenant, so a schedule only ever reports its own.
CREATE TABLE report_schedules (
  id          uuid PRIMARY KEY,
  tenant_id   uuid NOT NULL REFERENCES tenants(id),
  report_id   text NOT NULL CHECK (report_id ~ '^[a-z0-9-]{2,40}$'),
  filters     jsonb NOT NULL DEFAULT '{}'::jsonb,
  frequency   text NOT NULL CHECK (frequency IN ('daily', 'weekly', 'monthly')),
  local_time  time NOT NULL,
  dow         smallint CHECK (dow BETWEEN 1 AND 7),
  dom         smallint CHECK (dom BETWEEN 1 AND 31),
  recipients  jsonb NOT NULL,
  next_run_at timestamptz NOT NULL,
  last_run_at timestamptz,
  created_by  uuid NOT NULL REFERENCES staff(id),
  created_at  timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT report_schedules_day CHECK ((frequency = 'weekly') = (dow IS NOT NULL) AND (frequency = 'monthly') = (dom IS NOT NULL))
);
CREATE INDEX idx_report_schedules_next_run ON report_schedules (next_run_at);
SELECT enforce_tenant_rls('report_schedules');

-- One row per recipient per run; its id is the linkId of reporting.report_delivery.requested.v1. The file is stored encrypted;
-- only the SHA-256 of the link token is kept (an email retry mints a new token). 7 days, 3 downloads, a fresh OTP each time.
-- attempts/next_attempt_at drive the email retries (first try + 3); alerted_at is set when the last one fails (owner alert).
CREATE TABLE report_deliveries (
  id                 uuid PRIMARY KEY,
  tenant_id          uuid NOT NULL REFERENCES tenants(id),
  schedule_id        uuid NOT NULL REFERENCES report_schedules(id),
  run_at             timestamptz NOT NULL,
  channel            text NOT NULL CHECK (channel IN ('whatsapp', 'email')),
  recipient_staff_id uuid REFERENCES staff(id),
  recipient_email    bytea,
  format             text NOT NULL CHECK (format IN ('pdf', 'xlsx')),
  object_key         text NOT NULL,
  token_hash         text NOT NULL UNIQUE CHECK (token_hash ~ '^[0-9a-f]{64}$'),
  expires_at         timestamptz NOT NULL,
  max_downloads      integer NOT NULL DEFAULT 3 CHECK (max_downloads > 0),
  downloads          integer NOT NULL DEFAULT 0 CHECK (downloads >= 0),
  otp_hash           text,
  otp_expires_at     timestamptz,
  otp_attempts       integer NOT NULL DEFAULT 0,
  otp_challenge_id   uuid,
  status             text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'sent', 'failed')),
  attempts           integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
  next_attempt_at    timestamptz,
  alerted_at         timestamptz,
  created_at         timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT report_deliveries_cap CHECK (downloads <= max_downloads),
  CONSTRAINT report_deliveries_recipient CHECK ((recipient_staff_id IS NULL) <> (recipient_email IS NULL))
);
CREATE INDEX idx_report_deliveries_schedule ON report_deliveries (tenant_id, schedule_id, run_at);
CREATE INDEX idx_report_deliveries_retry ON report_deliveries (next_attempt_at) WHERE status = 'pending';
SELECT enforce_tenant_rls('report_deliveries');

-- The link is opened with no session: this returns the delivery's clinic (nothing else) so the caller can bind it before
-- reading the row under RLS (same as data_export_link_tenant, V3001).
CREATE FUNCTION report_delivery_link_tenant(p_hash text) RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public
AS $$ SELECT tenant_id FROM report_deliveries WHERE token_hash = p_hash $$;
REVOKE ALL ON FUNCTION report_delivery_link_tenant(text) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION report_delivery_link_tenant(text) TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();

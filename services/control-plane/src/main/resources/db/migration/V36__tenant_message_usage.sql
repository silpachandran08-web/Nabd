SET lock_timeout = '5s';
-- COM-015: the Control Plane's copy of each clinic's daily message usage, for billing (CEO-03 / DEC-35: allowance and markup are plan
-- data, so this keeps provider cost and counts only). Fed by comms.usage.reported.v1 from the Comms Gateway; one row per clinic, closed
-- clinic-local day, channel and Meta/DLT pricing category. No recipient, no message content, no PHI.
CREATE TABLE tenant_message_usage_daily (
  tenant_id     uuid        NOT NULL,
  day           date        NOT NULL,
  channel       text        NOT NULL CHECK (channel IN ('whatsapp', 'sms', 'email', 'voice')),
  category      text        NOT NULL CHECK (category ~ '^[a-z_]{1,40}$'),
  message_count bigint      NOT NULL CHECK (message_count >= 0),
  cost_minor    bigint      NOT NULL CHECK (cost_minor >= 0),
  currency      char(3)     NOT NULL,
  updated_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, day, channel, category)
);
-- migration-lint: allow MIG-001 control-plane database, the table is created in this file
CREATE INDEX idx_tenant_message_usage_day ON tenant_message_usage_daily (day, tenant_id);
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'control_app') THEN
        GRANT SELECT, INSERT, UPDATE ON tenant_message_usage_daily TO control_app;
    END IF;
END $$;

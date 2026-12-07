SET lock_timeout = '5s';
-- FIN-034: referral source tracking (everyone) and referral-fee rules (only where the market compliance flag allows).
-- The flag lives in master (platform table, no tenant_id, like master.kill_switches). A row that is absent means OFF; nothing is seeded,
-- so every market is off until the Nabd platform records counsel sign-off (DEC-43). Tenants cannot read or write it.

CREATE TABLE master.market_compliance_flags (
  region_code text NOT NULL CHECK (region_code IN ('IN', 'AE', 'SA', 'QA')),
  flag_code  text NOT NULL CHECK (flag_code IN ('referral_fees_allowed')),
  enabled    boolean NOT NULL,
  reason     text NOT NULL CHECK (char_length(reason) BETWEEN 1 AND 500),
  set_by     uuid,
  set_at     timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (region_code, flag_code)
);

CREATE TABLE referral_sources (
  id                  uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id           uuid NOT NULL REFERENCES tenants (id),
  kind                text NOT NULL CHECK (kind IN ('doctor', 'patient', 'camp', 'online', 'other')),
  name                text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120),
  external_doctor_ref text CHECK (external_doctor_ref IS NULL OR char_length(external_doctor_ref) <= 80),
  active              boolean NOT NULL DEFAULT true,
  created_by          uuid REFERENCES staff (id),
  created_at          timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_referral_sources_tenant ON referral_sources (tenant_id, kind, name);
SELECT enforce_tenant_rls('referral_sources');

-- One fee rule per referrer: a percent of the referred visits' revenue, or a fixed amount per visit (minor units).
CREATE TABLE referral_fee_rules (
  id          uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id   uuid NOT NULL REFERENCES tenants (id),
  referrer_id uuid NOT NULL REFERENCES referral_sources (id),
  percent     numeric(5,2) CHECK (percent >= 0 AND percent <= 100),
  fixed_minor bigint CHECK (fixed_minor >= 0),
  updated_by  uuid NOT NULL REFERENCES staff (id),
  updated_at  timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, referrer_id),
  CONSTRAINT referral_fee_rules_one_amount CHECK ((percent IS NULL) <> (fixed_minor IS NULL))
);
SELECT enforce_tenant_rls('referral_fee_rules');

-- Written only by the queue (visit) module; billing reads it for the report.
ALTER TABLE queue_entries ADD COLUMN referral_source_id uuid;
ALTER TABLE queue_entries ADD CONSTRAINT queue_entries_referral_source_fk FOREIGN KEY (referral_source_id) REFERENCES referral_sources (id) NOT VALID;

SELECT nabd_adopt_definer_functions();

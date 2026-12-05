SET lock_timeout = '5s';
-- COM-018: one WhatsApp onboarding case per clinic, run by platform ops (Meta business verification, display name, number, templates)
-- with a 10-business-day SLA. Operator-only data in the Control Plane database: no tenant RLS, no patient data, notes are ops text (no PHI).
CREATE TABLE whatsapp_onboarding_cases (
  id                 uuid        PRIMARY KEY,
  tenant_id          uuid        NOT NULL UNIQUE,
  region_code        text        NOT NULL CHECK (region_code ~ '^[a-z]{2,8}$'),
  step               text        NOT NULL DEFAULT 'docs'
                     CHECK (step IN ('docs', 'business_verified', 'display_name', 'number_registered', 'templates_approved', 'active')),
  owner_operator_id  uuid,
  sla_due_on         date        NOT NULL,
  started_at         timestamptz NOT NULL DEFAULT now(),
  activated_at       timestamptz,
  amber_flagged_at   timestamptz,
  notes              text        CHECK (notes IS NULL OR length(notes) <= 2000),
  updated_at         timestamptz NOT NULL DEFAULT now()
);
-- migration-lint: allow MIG-001 control-plane database, the table is created in this file
CREATE INDEX idx_whatsapp_onboarding_region_step ON whatsapp_onboarding_cases (region_code, step, started_at DESC);
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'control_app') THEN
        GRANT SELECT, INSERT, UPDATE ON whatsapp_onboarding_cases TO control_app;
    END IF;
END $$;

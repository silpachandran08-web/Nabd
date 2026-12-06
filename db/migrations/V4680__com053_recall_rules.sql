SET lock_timeout = '5s';
-- COM-053: recall rules. A rule says what makes a patient due back: a billed charge (scaling every 6 months), an active chronic
-- condition (the register's review date) or a vaccine dose (the child's calendar date). The nightly job turns triggers into recall_orders.
-- purpose is a care purpose only (recall_due is the MESSAGING class); a promotional purpose cannot be stored, so an under-18 profile can
-- never be sent a promotional recall (T-308). 'specialty_default' is reserved (no engine behind it yet); the API refuses it.
CREATE TABLE recall_rules (
  id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id           uuid NOT NULL REFERENCES tenants(id),
  name                text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 80),
  specialty           text,
  trigger_type        text NOT NULL CHECK (trigger_type IN ('charge', 'chronic_condition', 'vaccine', 'specialty_default')),
  trigger_ref         text CHECK (trigger_ref IS NULL OR length(btrim(trigger_ref)) BETWEEN 1 AND 64),
  interval_days       integer CHECK (interval_days BETWEEN 1 AND 730),
  callback_after_days integer NOT NULL DEFAULT 7 CHECK (callback_after_days BETWEEN 1 AND 90),
  max_messages        integer NOT NULL DEFAULT 2 CHECK (max_messages BETWEEN 1 AND 10),
  purpose             text NOT NULL DEFAULT 'recall_due' CHECK (purpose IN ('recall_due')),
  active              boolean NOT NULL DEFAULT true,
  created_at          timestamptz NOT NULL DEFAULT now(),
  updated_at          timestamptz NOT NULL DEFAULT now(),
  -- a charge rule needs a code and an interval; the other triggers take their date from the register / the vaccine calendar
  CONSTRAINT recall_rules_charge_needs CHECK (trigger_type <> 'charge' OR (trigger_ref IS NOT NULL AND interval_days IS NOT NULL))
);
CREATE INDEX idx_recall_rules_active ON recall_rules (tenant_id, trigger_type) WHERE active;
SELECT enforce_tenant_rls('recall_rules');

-- Nabd-defined starter rules (no tenant_id, no RLS, SELECT-only for nabd_app). match_names: the lower-case specialty names a clinic
-- may list in tenants.specialties; NULL = every clinic. Only intervals the story names are seeded (dental, acne); any other
-- specialty's starter rules need clinical sign-off before they are added (see DECISIONS_PENDING).
CREATE TABLE recall_rule_library (
  id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  specialty           text,
  match_names         text[],
  name                text NOT NULL,
  trigger_type        text NOT NULL CHECK (trigger_type IN ('charge', 'chronic_condition', 'vaccine')),
  trigger_ref         text,
  interval_days       integer CHECK (interval_days BETWEEN 1 AND 730),
  callback_after_days integer NOT NULL DEFAULT 7,
  max_messages        integer NOT NULL DEFAULT 2,
  UNIQUE (name)
);
INSERT INTO recall_rule_library (specialty, match_names, name, trigger_type, trigger_ref, interval_days) VALUES
  ('DENT', '{dental,dentistry}', 'Scaling and polishing recall', 'charge', 'Scaling', 183),
  ('DENT', '{dental,dentistry}', 'Root canal review', 'charge', 'RCT', 7),
  ('DENT', '{dental,dentistry}', 'Orthodontic adjustment', 'charge', 'Ortho adjustment', 28),
  ('DERM', '{dermatology}', 'Acne review', 'charge', 'Acne review', 28);
INSERT INTO recall_rule_library (specialty, match_names, name, trigger_type) VALUES
  (NULL, NULL, 'Chronic register review', 'chronic_condition'),
  (NULL, NULL, 'Vaccine dose due', 'vaccine');
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON recall_rule_library FROM nabd_app;
    GRANT SELECT ON recall_rule_library TO nabd_app;
  END IF;
END $$;

-- One recall per (patient, rule, source object): the nightly job is idempotent. source_ref is the invoice id (charge), the chronic
-- condition id (register) or the dose code (vaccine).
ALTER TABLE recall_orders ADD COLUMN source_ref text;
-- migration-lint: allow MIG-001 the column is new (all NULL), the partial index is empty at creation; CONCURRENTLY cannot run in the Flyway transaction
CREATE UNIQUE INDEX uq_recall_orders_rule_source ON recall_orders (tenant_id, patient_id, rule_id, source_ref) WHERE source_ref IS NOT NULL;
SELECT nabd_adopt_definer_functions();

SET lock_timeout = '5s';
-- COM-059 (FRD PAT-25): a patient's personal referral code and the clinic credit the referrer earns when the friend's first visit is paid.
-- No cash payout exists anywhere: the reward type is one of three clinic credits (CHECK below and 422 CASH_NOT_ALLOWED in the API; DEC-43).
-- The programme is OFF until the owner turns it on (no row or referral_enabled = false); KSA also needs the advertising-permit acknowledgement.

ALTER TABLE engagement_settings
  ADD COLUMN IF NOT EXISTS referral_enabled          boolean NOT NULL DEFAULT false,
  ADD COLUMN IF NOT EXISTS referral_reward_type      text,
  ADD COLUMN IF NOT EXISTS referral_amount_minor     bigint,
  ADD COLUMN IF NOT EXISTS referral_addon_charge_code text,
  ADD COLUMN IF NOT EXISTS referral_monthly_cap      integer NOT NULL DEFAULT 5,
  ADD COLUMN IF NOT EXISTS referral_expiry_days      integer NOT NULL DEFAULT 90,
  ADD COLUMN IF NOT EXISTS referral_permit_ack_at    timestamptz;
ALTER TABLE engagement_settings ADD CONSTRAINT engagement_settings_referral_reward_type
  CHECK (referral_reward_type IS NULL OR referral_reward_type IN ('discount', 'addon', 'wallet_credit')) NOT VALID;
ALTER TABLE engagement_settings ADD CONSTRAINT engagement_settings_referral_ranges
  CHECK (referral_monthly_cap BETWEEN 1 AND 50 AND referral_expiry_days BETWEEN 1 AND 365 AND (referral_amount_minor IS NULL OR referral_amount_minor > 0)) NOT VALID;
ALTER TABLE engagement_settings ADD CONSTRAINT engagement_settings_referral_on_needs_type
  CHECK (NOT referral_enabled OR referral_reward_type IS NOT NULL) NOT VALID;
ALTER TABLE engagement_settings VALIDATE CONSTRAINT engagement_settings_referral_reward_type;
ALTER TABLE engagement_settings VALIDATE CONSTRAINT engagement_settings_referral_ranges;
ALTER TABLE engagement_settings VALIDATE CONSTRAINT engagement_settings_referral_on_needs_type;

-- One code per patient per clinic.
CREATE TABLE referral_codes (
  id          uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id   uuid NOT NULL REFERENCES tenants(id),
  patient_id  uuid NOT NULL,
  code        text NOT NULL CHECK (code ~ '^[A-Z0-9]{6,12}$'),
  created_at  timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT referral_codes_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT uq_referral_codes_code UNIQUE (tenant_id, code),
  CONSTRAINT uq_referral_codes_patient UNIQUE (tenant_id, patient_id)
);
SELECT enforce_tenant_rls('referral_codes');

-- One row per referred patient (a patient is referred once). pending: attributed, first paid visit not seen yet. qualified: the
-- reward was decided (event published); rewarded: billing issued the credit (reward_ref = patient_advances.id); capped: the referrer's
-- monthly cap was reached; rejected: reserved for a later manual review.
CREATE TABLE referral_attributions (
  id                  uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id           uuid NOT NULL REFERENCES tenants(id),
  code_id             uuid NOT NULL REFERENCES referral_codes(id) ON DELETE CASCADE, -- erasing the referrer removes the code and its attributions
  referred_patient_id uuid NOT NULL,
  status              text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'qualified', 'rewarded', 'rejected', 'capped')),
  first_encounter_id  uuid,
  reward_ref          uuid,
  qualified_at        timestamptz,
  rewarded_at         timestamptz,
  created_at          timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT referral_attributions_patient_fk FOREIGN KEY (tenant_id, referred_patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT uq_referral_attributions_referred UNIQUE (tenant_id, referred_patient_id)
);
CREATE INDEX idx_referral_attributions_code ON referral_attributions (tenant_id, code_id, status, qualified_at);
CREATE INDEX idx_referral_attributions_waiting ON referral_attributions (tenant_id, created_at) WHERE status = 'pending' AND first_encounter_id IS NOT NULL;
SELECT enforce_tenant_rls('referral_attributions');

-- Billing owns the money: the referrer's reward is a held credit in patient_advances (applied by the FIN-021 checkout path, never refunded to a
-- payment source), tagged with its source and the attribution, expiring after the clinic's expiry days.
ALTER TABLE patient_advances ADD COLUMN IF NOT EXISTS expires_at timestamptz;
ALTER TABLE patient_advances ADD COLUMN IF NOT EXISTS source_ref uuid;
ALTER TABLE patient_advances DROP CONSTRAINT IF EXISTS patient_advances_source_check;
ALTER TABLE patient_advances ADD CONSTRAINT patient_advances_source_check
  CHECK (source IN ('deposit', 'overpayment', 'package_credit', 'membership', 'referral_reward')) NOT VALID;
ALTER TABLE patient_advances VALIDATE CONSTRAINT patient_advances_source_check;
-- migration-lint: allow MIG-001 patient_advances is a small table created in V3990 (deposits only); CONCURRENTLY cannot run inside Flyway's transaction
CREATE UNIQUE INDEX IF NOT EXISTS uq_patient_advances_source_ref ON patient_advances (tenant_id, source_ref) WHERE source_ref IS NOT NULL;

SELECT nabd_adopt_definer_functions();

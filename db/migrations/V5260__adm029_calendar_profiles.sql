SET lock_timeout = '5s';
-- ADM-029: the clinic's own weekend, Friday (Jumu'ah) break and Hijri display. Owned by organization.setup.
-- No row = the clinic never set it: slots stay as before (no weekend closed) and the screen shows the region's defaults.
-- A new clinic gets its row from provisioning (seed_masters) copied from regions. Non-PHI.
-- NEEDS LOCAL CHECK: the per-region weekend, the Friday break window and Hijri-on defaults await a GCC reviewer (DECISIONS_PENDING).
-- Hijri is Umm al-Qura (java.time HijrahChronology); a moon-sighting month can differ by one day from the printed date.
ALTER TABLE regions
  ADD COLUMN IF NOT EXISTS weekend_days text[] NOT NULL DEFAULT ARRAY['saturday','sunday'],
  ADD COLUMN IF NOT EXISTS show_hijri_default boolean NOT NULL DEFAULT false,
  ADD COLUMN IF NOT EXISTS friday_break_default jsonb;
UPDATE regions SET weekend_days = ARRAY['friday','saturday'], show_hijri_default = true,
       friday_break_default = '{"from":"11:30","to":"13:30"}'::jsonb WHERE code IN ('SA', 'QA');
UPDATE regions SET weekend_days = ARRAY['saturday','sunday'], show_hijri_default = true,
       friday_break_default = '{"from":"11:30","to":"13:30"}'::jsonb WHERE code = 'AE';

CREATE TABLE calendar_profiles (
  tenant_id       uuid PRIMARY KEY REFERENCES tenants (id),
  weekend_days    text[] NOT NULL DEFAULT '{}',
  friday_break    jsonb,
  show_hijri      boolean NOT NULL DEFAULT false,
  hijri_variant   text NOT NULL DEFAULT 'umm_al_qura',
  profile_version int NOT NULL DEFAULT 1,
  updated_at      timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE calendar_profiles ADD CONSTRAINT calendar_profiles_weekend_ck
  CHECK (weekend_days <@ ARRAY['monday','tuesday','wednesday','thursday','friday','saturday','sunday'] AND cardinality(weekend_days) <= 3) NOT VALID;
ALTER TABLE calendar_profiles ADD CONSTRAINT calendar_profiles_variant_ck CHECK (hijri_variant IN ('umm_al_qura')) NOT VALID;
SELECT enforce_tenant_rls('calendar_profiles');

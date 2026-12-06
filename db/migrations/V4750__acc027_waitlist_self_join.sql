SET lock_timeout = '5s';
-- ACC-027: a patient joins the waitlist from WhatsApp for one doctor or for any doctor of a specialty on a day (optional time window),
-- and freed slots are offered to eligible entries. scope 'doctor' = the existing desk entry (doctor_id set); scope 'day' = any doctor
-- of specialty_code on preferred_date. offered_doctor_id names the doctor of a live offer (needed because a day entry has no doctor_id).
ALTER TABLE waitlist_entries
  ADD COLUMN scope text NOT NULL DEFAULT 'doctor' CHECK (scope IN ('doctor', 'day')),
  ADD COLUMN specialty_code text NULL,
  ADD COLUMN preferred_date date NULL,
  ADD COLUMN window_start time NULL,
  ADD COLUMN window_end time NULL,
  ADD COLUMN channel text NOT NULL DEFAULT 'desk' CHECK (channel IN ('desk', 'chat')),
  ADD COLUMN offered_doctor_id uuid NULL;
ALTER TABLE waitlist_entries ALTER COLUMN doctor_id DROP NOT NULL;
ALTER TABLE waitlist_entries ADD CONSTRAINT chk_waitlist_scope CHECK (
  (scope = 'doctor' AND doctor_id IS NOT NULL)
  OR (scope = 'day' AND doctor_id IS NULL AND specialty_code IS NOT NULL AND preferred_date IS NOT NULL)) NOT VALID;
ALTER TABLE waitlist_entries VALIDATE CONSTRAINT chk_waitlist_scope;
ALTER TABLE waitlist_entries ADD CONSTRAINT chk_waitlist_window CHECK (
  window_start IS NULL OR window_end IS NULL OR window_start < window_end) NOT VALID;
ALTER TABLE waitlist_entries VALIDATE CONSTRAINT chk_waitlist_window;

-- one active membership per patient, doctor (or specialty for a day entry) and preferred day; desk entries have no day, so they keep the old one-per-doctor rule
DROP INDEX IF EXISTS uq_waitlist_active_membership;
-- migration-lint: allow MIG-001 waitlist_entries holds a handful of live rows per tenant and the migrator runs before traffic; CONCURRENTLY hangs Flyway
CREATE UNIQUE INDEX uq_waitlist_active_membership ON waitlist_entries
  (tenant_id, patient_id, coalesce(doctor_id, '00000000-0000-0000-0000-000000000000'::uuid), coalesce(specialty_code, ''), coalesce(preferred_date, '1970-01-01'::date))
  WHERE status IN ('waiting', 'offered');

-- one row per offer of a slot to an entry; broadcast mode makes several 'open' rows for one slot
CREATE TABLE waitlist_offers (
  id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id         uuid NOT NULL REFERENCES tenants(id),
  waitlist_entry_id uuid NOT NULL REFERENCES waitlist_entries(id) ON DELETE CASCADE, -- PLT-048: erasing an entry takes its offers
  doctor_id         uuid NOT NULL,
  slot_start        timestamptz NOT NULL,
  status            text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'accepted', 'expired', 'lost')),
  expires_at        timestamptz NOT NULL,
  created_at        timestamptz NOT NULL DEFAULT now(),
  decided_at        timestamptz NULL
);
SELECT enforce_tenant_rls('waitlist_offers');
-- first accept wins, enforced by the database: only one accepted offer per doctor and slot
CREATE UNIQUE INDEX uq_waitlist_offers_slot_winner ON waitlist_offers (tenant_id, doctor_id, slot_start) WHERE status = 'accepted';
CREATE INDEX idx_waitlist_offers_entry ON waitlist_offers (tenant_id, waitlist_entry_id, slot_start);
CREATE INDEX idx_waitlist_offers_slot ON waitlist_offers (tenant_id, doctor_id, slot_start, status);

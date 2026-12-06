SET lock_timeout = '5s';
-- IDC-033: the tenant side of the Nabd identity link. patients.person_ref is the clinic's pairwise reference to a Person:
-- base64url(HMAC-SHA256(region_link_key, person_id || tenant_id)), so two clinics hold different values for one Person and a leaked
-- export cannot be joined across clinics. The Person itself lives in the identity schema (db/identity/migrations/V2) and is
-- never readable from here. person_link_challenges holds the WhatsApp OTP challenge a desk or patient answers to link: only a keyed
-- hash of the code, bound to one patient, single use, with an attempt counter and a per-number issue log for the rate limit.
ALTER TABLE patients ADD COLUMN person_ref text;
-- migration-lint: allow MIG-001 Flyway runs in a transaction; partial index over a nullable column that starts empty
CREATE INDEX idx_patients_person_ref ON patients (tenant_id, person_ref) WHERE person_ref IS NOT NULL;

CREATE TABLE person_link_challenges (
  id          text PRIMARY KEY CHECK (id ~ '^[A-Za-z0-9_-]{16,64}$'),
  tenant_id   uuid NOT NULL REFERENCES tenants(id),
  patient_id  uuid NOT NULL REFERENCES patients(id),
  phone_hash  text NOT NULL CHECK (phone_hash ~ '^[0-9a-f]{64}$'),
  otp_hash    text NOT NULL,
  attempts    int NOT NULL DEFAULT 0,
  expires_at  timestamptz NOT NULL,
  consumed_at timestamptz,
  created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_person_link_challenges_patient ON person_link_challenges (tenant_id, patient_id, created_at DESC);
CREATE INDEX idx_person_link_challenges_phone ON person_link_challenges (tenant_id, phone_hash, created_at DESC);
SELECT enforce_tenant_rls('person_link_challenges');

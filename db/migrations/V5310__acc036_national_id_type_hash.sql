SET lock_timeout = '5s';
-- ACC-036: an Emirates ID is stored sealed in national_id_enc as before; national_id_hash is its keyed HMAC (per tenant and type) for
-- duplicate detection, never the number. Rows written before this change have no hash (it cannot be derived without reading each sealed
-- value); a duplicate is only detected against rows saved from now on. national_id_type = 'emirates_id' when the number was validated.
ALTER TABLE patients
  ADD COLUMN IF NOT EXISTS national_id_type text,
  ADD COLUMN IF NOT EXISTS national_id_hash text;
ALTER TABLE patients DROP CONSTRAINT IF EXISTS patients_national_id_type_chk;
ALTER TABLE patients ADD CONSTRAINT patients_national_id_type_chk
  CHECK (national_id_type IS NULL OR national_id_type IN ('emirates_id')) NOT VALID;
-- migration-lint: allow MIG-001 partial index on the new nullable hash column (empty at creation); CONCURRENTLY cannot run in the Flyway transaction (V150 precedent)
CREATE INDEX IF NOT EXISTS idx_patients_national_id_hash ON patients (tenant_id, national_id_hash) WHERE national_id_hash IS NOT NULL;

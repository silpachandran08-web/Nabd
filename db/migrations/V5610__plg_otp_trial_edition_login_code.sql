SET lock_timeout = '5s';
-- PLG-OTP / ADM-003: the edition the visitor picked, a claim token hash (proves the browser that verified the OTP) and the
-- owner's one-time first-login code (hash only, short TTL, single use, attempt cap). master.trial_signups is an operator table
-- (no tenant RLS); only hashes are stored, the code and the claim token exist in the HTTP response and nowhere else.
ALTER TABLE master.trial_signups ADD COLUMN IF NOT EXISTS edition text NOT NULL DEFAULT 'clinic';
ALTER TABLE master.trial_signups ADD CONSTRAINT trial_signups_edition_check
  CHECK (edition IN ('clinic', 'polyclinic', 'pharmacy', 'lab')) NOT VALID;
ALTER TABLE master.trial_signups VALIDATE CONSTRAINT trial_signups_edition_check;
ALTER TABLE master.trial_signups ADD COLUMN IF NOT EXISTS claim_hash text;
ALTER TABLE master.trial_signups ADD COLUMN IF NOT EXISTS login_code_hash text;
ALTER TABLE master.trial_signups ADD COLUMN IF NOT EXISTS login_code_expires_at timestamptz;
ALTER TABLE master.trial_signups ADD COLUMN IF NOT EXISTS login_code_used_at timestamptz;
ALTER TABLE master.trial_signups ADD COLUMN IF NOT EXISTS login_attempts int NOT NULL DEFAULT 0;
ALTER TABLE master.trial_signups ADD COLUMN IF NOT EXISTS login_code_issues int NOT NULL DEFAULT 0;

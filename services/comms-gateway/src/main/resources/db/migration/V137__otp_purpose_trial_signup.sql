SET lock_timeout = '5s';
-- PLG-OTP: the public trial sign-up has no tenant yet; its OTP rows carry purpose trial_signup and a NULL tenant (OtpService refuses
-- a tenant for this purpose). Widen the purpose check; nothing else changes.
ALTER TABLE otp_send_log DROP CONSTRAINT IF EXISTS otp_send_log_purpose_check;
ALTER TABLE otp_send_log ADD CONSTRAINT otp_send_log_purpose_check
  CHECK (purpose IN ('staff_login','patient_link','patient_reverify','trial_signup')) NOT VALID;
ALTER TABLE otp_send_log VALIDATE CONSTRAINT otp_send_log_purpose_check;

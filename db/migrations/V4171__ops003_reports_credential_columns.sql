SET lock_timeout = '5s';
-- OPS-003 (QA-A D3): V4170 hid owners.pin_hash only. nabd_reports must read no credential column on staff or owners either
-- (pin_hash, MFA secrets, invite/reset token hashes, WhatsApp OTP hash). Reports name the staff columns they need, never SELECT *.
DO $$
DECLARE
  t text;
  cols text;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_reports') THEN RETURN; END IF;
  FOREACH t IN ARRAY ARRAY['staff', 'owners'] LOOP
    SELECT string_agg(quote_ident(attname), ', ') INTO cols
      FROM pg_attribute WHERE attrelid = ('public.' || t)::regclass AND attnum > 0 AND NOT attisdropped
       AND attname NOT IN ('pin_hash', 'mfa_secret_enc', 'mfa_pending_secret_enc', 'invite_token_hash', 'pin_reset_token_hash', 'whatsapp_otp_hash');
    EXECUTE format('REVOKE SELECT ON public.%I FROM nabd_reports', t);
    EXECUTE format('GRANT SELECT (%s) ON public.%I TO nabd_reports', cols, t);
  END LOOP;
END $$;

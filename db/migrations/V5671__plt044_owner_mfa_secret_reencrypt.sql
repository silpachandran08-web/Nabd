-- PLT-044: the key-rotation job (CryptoReencryptJob) must rewrite owners.mfa_secret_enc / mfa_pending_secret_enc, but V1360
-- keeps those columns unreadable by nabd_app. Two SECURITY DEFINER functions give the job ciphertext-only access (no PIN
-- hash, no plaintext); the job rewrites with a compare-and-set so a value changed meanwhile by the app is never overwritten.
SET lock_timeout = '5s';

CREATE OR REPLACE FUNCTION owner_mfa_secrets()
  RETURNS TABLE (id uuid, mfa_secret_enc bytea, mfa_pending_secret_enc bytea)
  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS $$
  SELECT o.id, o.mfa_secret_enc, o.mfa_pending_secret_enc FROM owners o
$$;

CREATE OR REPLACE FUNCTION owner_mfa_secret_cas(p_column text, p_id uuid, p_old bytea, p_new bytea) RETURNS integer
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE n integer;
BEGIN
  -- only a versioned ciphertext (first byte = FieldCipher format version 1 or 2) may be written back
  IF p_new IS NULL OR length(p_new) < 2 OR get_byte(p_new, 0) NOT IN (1, 2) THEN
    RAISE EXCEPTION 'invalid ciphertext format';
  END IF;
  IF p_column = 'mfa_secret_enc' THEN
    UPDATE owners SET mfa_secret_enc = p_new WHERE id = p_id AND mfa_secret_enc = p_old;
  ELSIF p_column = 'mfa_pending_secret_enc' THEN
    UPDATE owners SET mfa_pending_secret_enc = p_new WHERE id = p_id AND mfa_pending_secret_enc = p_old;
  ELSE
    RAISE EXCEPTION 'unsupported column';
  END IF;
  GET DIAGNOSTICS n = ROW_COUNT;
  RETURN n;
END $$;

REVOKE ALL ON FUNCTION owner_mfa_secrets() FROM PUBLIC;
REVOKE ALL ON FUNCTION owner_mfa_secret_cas(text, uuid, bytea, bytea) FROM PUBLIC;

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION owner_mfa_secrets() TO nabd_app;
    GRANT EXECUTE ON FUNCTION owner_mfa_secret_cas(text, uuid, bytea, bytea) TO nabd_app;
  END IF;
END $$;

SELECT nabd_adopt_definer_functions();

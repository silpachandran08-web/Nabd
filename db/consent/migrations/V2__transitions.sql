SET lock_timeout = '5s';
-- IDC-040: the state machine. REQUESTED -> PATIENT_APPROVED -> DOCTOR_APPROVED -> ACTIVE -> EXPIRED | REVOKED, plus DENIED and CANCELLED, and
-- the break-the-glass shortcut REQUESTED -> ACTIVE (review_due_at is mandatory for it). These SECURITY DEFINER functions, owned by
-- nabd_consent_owner, are the ONLY way nabd_exchange changes a consent row; each locks the artefact row first (so concurrent transitions
-- and the per-artefact event chain are serialized), checks the transition, writes the row and appends one consent_events row.
-- Failures use custom SQLSTATEs the service maps to HTTP: CN001 not found, CN002 illegal transition, CN003 widening forbidden, CN004 stale
-- body hash, CN005 access limit reached, CN006 signature required, CN007 nothing to narrow, CN008 append-only.
-- The canonical body, its SHA-256 and the JWS are computed by the service (RFC 8785 is not available in SQL): this layer stores them and
-- refuses a transition whose hash is not the artefact's current one.

CREATE FUNCTION consent.lock_artefact(p_id uuid) RETURNS consent.consent_artefacts LANGUAGE plpgsql SET search_path = consent, pg_catalog AS $$
DECLARE a consent.consent_artefacts;
BEGIN
  SELECT * INTO a FROM consent.consent_artefacts WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'artefact not found' USING ERRCODE = 'CN001'; END IF;
  RETURN a;
END $$;

CREATE FUNCTION consent.append_event(p_id uuid, p_type text, p_from text, p_to text, p_actor_type text, p_actor uuid, p_detail jsonb, p_at timestamptz)
RETURNS void LANGUAGE sql SET search_path = consent, pg_catalog AS $$
  INSERT INTO consent.consent_events (artefact_id, seq, event_type, from_status, to_status, actor_type, actor_ref, detail, created_at, row_hash)
  VALUES (p_id, 0, p_type, p_from, p_to, p_actor_type, p_actor, coalesce(p_detail, '{}'::jsonb), p_at, '')
$$;

CREATE FUNCTION consent.request(p_region text, p_person uuid, p_requesting uuid, p_providing uuid, p_purpose text, p_categories text[],
    p_valid_until timestamptz, p_break_glass boolean, p_review_due timestamptz, p_storage text, p_erase_at timestamptz, p_max_access int,
    p_actor uuid, p_body jsonb, p_body_hash text, p_at timestamptz)
RETURNS TABLE (id uuid, public_ref text) LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE n int; yr int := extract(year FROM p_at AT TIME ZONE 'UTC')::int; new_id uuid := gen_random_uuid(); ref text;
BEGIN
  INSERT INTO consent.public_ref_counters AS c (region, year, last_value) VALUES (p_region, yr, 1)
    ON CONFLICT (region, year) DO UPDATE SET last_value = c.last_value + 1 RETURNING c.last_value INTO n;
  ref := 'C-' || p_region || '-' || yr || '-' || lpad(n::text, 6, '0');
  INSERT INTO consent.consent_artefacts (id, public_ref, region, person_id, requesting_tenant_id, providing_tenant_id, purpose_code, categories,
      break_glass, review_due_at, storage_mode, data_erase_at, max_access_count, body, body_hash, requested_by, valid_until, created_at, updated_at)
  VALUES (new_id, ref, p_region, p_person, p_requesting, p_providing, p_purpose, p_categories, p_break_glass, p_review_due, p_storage,
      p_erase_at, p_max_access, p_body, p_body_hash, p_actor, p_valid_until, p_at, p_at);
  PERFORM consent.append_event(new_id, 'REQUESTED', NULL, 'REQUESTED', CASE WHEN p_actor IS NULL THEN 'system' ELSE 'staff' END, p_actor,
      jsonb_build_object('bodyHash', p_body_hash, 'breakGlass', p_break_glass), p_at);
  RETURN QUERY SELECT new_id, ref;
END $$;

-- p_capacity PATIENT: REQUESTED -> PATIENT_APPROVED; DOCTOR: PATIENT_APPROVED -> DOCTOR_APPROVED. The approval is of one exact body hash.
CREATE FUNCTION consent.approve(p_id uuid, p_capacity text, p_approver uuid, p_channel text, p_body_hash text, p_at timestamptz)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE a consent.consent_artefacts; target text;
BEGIN
  a := consent.lock_artefact(p_id);
  target := CASE WHEN p_capacity = 'PATIENT' AND a.status = 'REQUESTED' THEN 'PATIENT_APPROVED'
                 WHEN p_capacity = 'DOCTOR' AND a.status = 'PATIENT_APPROVED' THEN 'DOCTOR_APPROVED' END;
  IF target IS NULL OR a.valid_until <= p_at THEN RAISE EXCEPTION 'illegal transition % by % from %', 'APPROVE', p_capacity, a.status USING ERRCODE = 'CN002'; END IF;
  IF a.body_hash <> p_body_hash THEN RAISE EXCEPTION 'the artefact changed since it was shown' USING ERRCODE = 'CN004'; END IF;
  INSERT INTO consent.consent_approvals (artefact_id, capacity, decision, channel, approver_ref, approved_body_hash, approved_categories, decided_at)
  VALUES (p_id, p_capacity, 'APPROVED', p_channel, p_approver, p_body_hash, a.categories, p_at);
  UPDATE consent.consent_artefacts SET status = target, updated_at = p_at WHERE id = p_id;
  PERFORM consent.append_event(p_id, 'APPROVED', a.status, target, CASE WHEN p_capacity = 'PATIENT' THEN 'patient' ELSE 'staff' END, p_approver,
      jsonb_build_object('capacity', p_capacity, 'channel', p_channel, 'bodyHash', p_body_hash), p_at);
  RETURN target;
END $$;

CREATE FUNCTION consent.deny(p_id uuid, p_capacity text, p_approver uuid, p_channel text, p_at timestamptz)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE a consent.consent_artefacts;
BEGIN
  a := consent.lock_artefact(p_id);
  IF NOT ((p_capacity = 'PATIENT' AND a.status = 'REQUESTED') OR (p_capacity = 'DOCTOR' AND a.status = 'PATIENT_APPROVED')) THEN
    RAISE EXCEPTION 'illegal transition % by % from %', 'DENY', p_capacity, a.status USING ERRCODE = 'CN002';
  END IF;
  INSERT INTO consent.consent_approvals (artefact_id, capacity, decision, channel, approver_ref, approved_body_hash, approved_categories, decided_at)
  VALUES (p_id, p_capacity, 'DENIED', p_channel, p_approver, a.body_hash, a.categories, p_at);
  UPDATE consent.consent_artefacts SET status = 'DENIED', updated_at = p_at, closed_at = p_at WHERE id = p_id;
  PERFORM consent.append_event(p_id, 'DENIED', a.status, 'DENIED', CASE WHEN p_capacity = 'PATIENT' THEN 'patient' ELSE 'staff' END, p_approver,
      jsonb_build_object('capacity', p_capacity, 'channel', p_channel), p_at);
  RETURN 'DENIED';
END $$;

CREATE FUNCTION consent.cancel(p_id uuid, p_actor uuid, p_at timestamptz)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE a consent.consent_artefacts;
BEGIN
  a := consent.lock_artefact(p_id);
  IF a.status NOT IN ('REQUESTED', 'PATIENT_APPROVED', 'DOCTOR_APPROVED') THEN
    RAISE EXCEPTION 'illegal transition % from %', 'CANCEL', a.status USING ERRCODE = 'CN002';
  END IF;
  UPDATE consent.consent_artefacts SET status = 'CANCELLED', updated_at = p_at, closed_at = p_at WHERE id = p_id;
  PERFORM consent.append_event(p_id, 'CANCELLED', a.status, 'CANCELLED', 'staff', p_actor, '{}'::jsonb, p_at);
  RETURN 'CANCELLED';
END $$;

-- Narrowing only: the new categories must be a strict, non-empty subset of the current ones. An approval already given stays valid
-- because it covers (approved_categories) a superset of what the artefact now allows. On an ACTIVE artefact the new body must be re-signed.
CREATE FUNCTION consent.narrow(p_id uuid, p_categories text[], p_actor uuid, p_body jsonb, p_body_hash text, p_signature text, p_kid text, p_at timestamptz)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE a consent.consent_artefacts;
BEGIN
  a := consent.lock_artefact(p_id);
  IF a.status NOT IN ('REQUESTED', 'PATIENT_APPROVED', 'DOCTOR_APPROVED', 'ACTIVE') THEN
    RAISE EXCEPTION 'illegal transition % from %', 'NARROW', a.status USING ERRCODE = 'CN002';
  END IF;
  IF p_categories IS NULL OR cardinality(p_categories) < 1 OR NOT (p_categories <@ a.categories) THEN
    RAISE EXCEPTION 'a consent can only be narrowed' USING ERRCODE = 'CN003';
  END IF;
  IF a.categories <@ p_categories THEN RAISE EXCEPTION 'nothing to narrow' USING ERRCODE = 'CN007'; END IF;
  IF a.status = 'ACTIVE' AND (p_signature IS NULL OR p_kid IS NULL) THEN RAISE EXCEPTION 'a signed artefact needs a new signature' USING ERRCODE = 'CN006'; END IF;
  UPDATE consent.consent_artefacts SET categories = p_categories, body = p_body, body_hash = p_body_hash, updated_at = p_at,
      signature_jws = CASE WHEN a.status = 'ACTIVE' THEN p_signature ELSE signature_jws END,
      signing_kid = CASE WHEN a.status = 'ACTIVE' THEN p_kid ELSE signing_kid END
   WHERE id = p_id;
  PERFORM consent.append_event(p_id, 'NARROWED', a.status, a.status, 'staff', p_actor,
      jsonb_build_object('from', to_jsonb(a.categories), 'to', to_jsonb(p_categories), 'bodyHash', p_body_hash), p_at);
  RETURN a.status;
END $$;

-- DOCTOR_APPROVED -> ACTIVE, or REQUESTED -> ACTIVE for break-the-glass only. Both approvals must be APPROVED and still cover every category.
CREATE FUNCTION consent.activate(p_id uuid, p_body_hash text, p_signature text, p_kid text, p_at timestamptz)
RETURNS timestamptz LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE a consent.consent_artefacts; ok int;
BEGIN
  a := consent.lock_artefact(p_id);
  IF NOT (a.status = 'DOCTOR_APPROVED' OR (a.status = 'REQUESTED' AND a.break_glass)) OR a.valid_until <= p_at THEN
    RAISE EXCEPTION 'illegal transition % from %', 'ACTIVATE', a.status USING ERRCODE = 'CN002';
  END IF;
  IF a.body_hash <> p_body_hash THEN RAISE EXCEPTION 'the artefact changed since it was signed' USING ERRCODE = 'CN004'; END IF;
  IF p_signature IS NULL OR p_kid IS NULL THEN RAISE EXCEPTION 'activation needs a signature' USING ERRCODE = 'CN006'; END IF;
  IF NOT a.break_glass THEN
    SELECT count(DISTINCT capacity) INTO ok FROM consent.consent_approvals
     WHERE artefact_id = p_id AND decision = 'APPROVED' AND a.categories <@ approved_categories;
    IF ok <> 2 THEN RAISE EXCEPTION 'approvals missing or no longer cover the artefact' USING ERRCODE = 'CN002'; END IF;
  END IF;
  UPDATE consent.consent_artefacts SET status = 'ACTIVE', signature_jws = p_signature, signing_kid = p_kid, activated_at = p_at, updated_at = p_at WHERE id = p_id;
  PERFORM consent.append_event(p_id, 'ACTIVATED', a.status, 'ACTIVE', 'system', NULL, jsonb_build_object('bodyHash', p_body_hash, 'kid', p_kid), p_at);
  RETURN a.valid_until;
END $$;

CREATE FUNCTION consent.revoke(p_id uuid, p_actor_type text, p_actor uuid, p_at timestamptz)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE a consent.consent_artefacts;
BEGIN
  a := consent.lock_artefact(p_id);
  IF a.status <> 'ACTIVE' THEN RAISE EXCEPTION 'illegal transition % from %', 'REVOKE', a.status USING ERRCODE = 'CN002'; END IF;
  UPDATE consent.consent_artefacts SET status = 'REVOKED', updated_at = p_at, closed_at = p_at WHERE id = p_id;
  PERFORM consent.append_event(p_id, 'REVOKED', 'ACTIVE', 'REVOKED', p_actor_type, p_actor, '{}'::jsonb, p_at);
  RETURN 'REVOKED';
END $$;

-- Any open artefact whose validity has run out. Not callable early.
CREATE FUNCTION consent.expire(p_id uuid, p_at timestamptz)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE a consent.consent_artefacts;
BEGIN
  a := consent.lock_artefact(p_id);
  IF a.status NOT IN ('REQUESTED', 'PATIENT_APPROVED', 'DOCTOR_APPROVED', 'ACTIVE') OR a.valid_until > p_at THEN
    RAISE EXCEPTION 'illegal transition % from %', 'EXPIRE', a.status USING ERRCODE = 'CN002';
  END IF;
  UPDATE consent.consent_artefacts SET status = 'EXPIRED', updated_at = p_at, closed_at = p_at WHERE id = p_id;
  PERFORM consent.append_event(p_id, 'EXPIRED', a.status, 'EXPIRED', 'system', NULL, '{}'::jsonb, p_at);
  RETURN 'EXPIRED';
END $$;

-- One disclosure: counts against max_access_count, writes the hash-chained access_log row and a consent_events row.
CREATE FUNCTION consent.record_access(p_id uuid, p_tenant uuid, p_actor uuid, p_detail jsonb, p_at timestamptz)
RETURNS int LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE a consent.consent_artefacts;
BEGIN
  a := consent.lock_artefact(p_id);
  IF a.status <> 'ACTIVE' OR a.valid_until <= p_at OR p_tenant NOT IN (a.requesting_tenant_id, a.providing_tenant_id) THEN
    RAISE EXCEPTION 'illegal transition % from %', 'ACCESS', a.status USING ERRCODE = 'CN002';
  END IF;
  IF a.max_access_count IS NOT NULL AND a.access_count >= a.max_access_count THEN RAISE EXCEPTION 'access limit reached' USING ERRCODE = 'CN005'; END IF;
  UPDATE consent.consent_artefacts SET access_count = access_count + 1, updated_at = p_at WHERE id = p_id;
  INSERT INTO consent.access_log (artefact_id, seq, accessor_tenant_id, accessor_ref, detail, created_at, row_hash)
  VALUES (p_id, 0, p_tenant, p_actor, coalesce(p_detail, '{}'::jsonb), p_at, '');
  PERFORM consent.append_event(p_id, 'ACCESSED', 'ACTIVE', 'ACTIVE', 'staff', p_actor, jsonb_build_object('tenantId', p_tenant), p_at);
  RETURN a.access_count + 1;
END $$;

-- lock_artefact and append_event are internals of the functions above: no EXECUTE for anyone else (default privileges revoked it from PUBLIC)
GRANT EXECUTE ON FUNCTION consent.request(text, uuid, uuid, uuid, text, text[], timestamptz, boolean, timestamptz, text, timestamptz, int, uuid, jsonb, text, timestamptz) TO nabd_exchange;
GRANT EXECUTE ON FUNCTION consent.approve(uuid, text, uuid, text, text, timestamptz) TO nabd_exchange;
GRANT EXECUTE ON FUNCTION consent.deny(uuid, text, uuid, text, timestamptz) TO nabd_exchange;
GRANT EXECUTE ON FUNCTION consent.cancel(uuid, uuid, timestamptz) TO nabd_exchange;
GRANT EXECUTE ON FUNCTION consent.narrow(uuid, text[], uuid, jsonb, text, text, text, timestamptz) TO nabd_exchange;
GRANT EXECUTE ON FUNCTION consent.activate(uuid, text, text, text, timestamptz) TO nabd_exchange;
GRANT EXECUTE ON FUNCTION consent.revoke(uuid, text, uuid, timestamptz) TO nabd_exchange;
GRANT EXECUTE ON FUNCTION consent.expire(uuid, timestamptz) TO nabd_exchange;
GRANT EXECUTE ON FUNCTION consent.record_access(uuid, uuid, uuid, jsonb, timestamptz) TO nabd_exchange;

SET lock_timeout = '5s';
-- IDC-058: an ABDM consent artefact (granted by the patient in her PHR app, notified by the HIE-CM to the clinic as HIP) is mirrored here as a
-- consent artefact of source ABDM. external_ref = the ABDM consentId (unique per source). external_scope keeps what ABDM granted and what is
-- checked again at every disclosure: hiTypes, the data date range, the ABDM expiry, the HIU id and the care contexts. The patient's ABDM approval
-- is the patient step (a PATIENT approval, channel ABDM), so a mirror starts in PATIENT_APPROVED; the facility's doctor approval and activation use
-- the ordinary transitions of V2. The HIU is not a Nabd facility: requesting_tenant_id is the HIP clinic itself (the row policy then shows the artefact
-- to the clinic only). A mirror is never widened: mirror_external is idempotent (a repeated notification returns the stored artefact and changes
-- nothing) and close_external only closes.
ALTER TABLE consent.consent_artefacts
  ADD COLUMN source         text NOT NULL DEFAULT 'NABD' CHECK (source IN ('NABD', 'ABDM')),
  ADD COLUMN external_ref   text CHECK (external_ref IS NULL OR length(external_ref) BETWEEN 1 AND 100),
  ADD COLUMN external_scope jsonb,
  ADD CONSTRAINT consent_artefacts_external CHECK ((source = 'NABD' AND external_ref IS NULL AND external_scope IS NULL)
                                                OR (source = 'ABDM' AND external_ref IS NOT NULL AND external_scope IS NOT NULL));
CREATE UNIQUE INDEX uq_consent_artefacts_external ON consent.consent_artefacts (source, external_ref) WHERE external_ref IS NOT NULL;

CREATE FUNCTION consent.mirror_external(p_region text, p_person uuid, p_tenant uuid, p_ref text, p_purpose text, p_categories text[],
    p_valid_until timestamptz, p_scope jsonb, p_body jsonb, p_body_hash text, p_at timestamptz)
RETURNS TABLE (id uuid, public_ref text, created boolean) LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE n int; yr int := extract(year FROM p_at AT TIME ZONE 'UTC')::int; new_id uuid := gen_random_uuid(); ref text; ex consent.consent_artefacts;
BEGIN
  SELECT * INTO ex FROM consent.consent_artefacts a WHERE a.source = 'ABDM' AND a.external_ref = p_ref FOR UPDATE;
  IF FOUND THEN
    -- the same consent id from another clinic or for another person is never a replay
    IF ex.providing_tenant_id <> p_tenant OR ex.person_id <> p_person THEN RAISE EXCEPTION 'external consent belongs to another party' USING ERRCODE = 'CN001'; END IF;
    RETURN QUERY SELECT ex.id, ex.public_ref, false;
    RETURN;
  END IF;
  INSERT INTO consent.public_ref_counters AS c (region, year, last_value) VALUES (p_region, yr, 1)
    ON CONFLICT (region, year) DO UPDATE SET last_value = c.last_value + 1 RETURNING c.last_value INTO n;
  ref := 'C-' || p_region || '-' || yr || '-' || lpad(n::text, 6, '0');
  INSERT INTO consent.consent_artefacts (id, public_ref, region, person_id, requesting_tenant_id, providing_tenant_id, purpose_code, categories, status,
      storage_mode, body, body_hash, valid_until, created_at, updated_at, source, external_ref, external_scope)
  VALUES (new_id, ref, p_region, p_person, p_tenant, p_tenant, p_purpose, p_categories, 'PATIENT_APPROVED', 'VIEW', p_body, p_body_hash, p_valid_until,
      p_at, p_at, 'ABDM', p_ref, p_scope);
  INSERT INTO consent.consent_approvals (artefact_id, capacity, decision, channel, approver_ref, approved_body_hash, approved_categories, decided_at)
  VALUES (new_id, 'PATIENT', 'APPROVED', 'ABDM', p_person, p_body_hash, p_categories, p_at);
  PERFORM consent.append_event(new_id, 'REQUESTED', NULL, 'REQUESTED', 'system', NULL, jsonb_build_object('bodyHash', p_body_hash, 'source', 'ABDM'), p_at);
  PERFORM consent.append_event(new_id, 'APPROVED', 'REQUESTED', 'PATIENT_APPROVED', 'patient', p_person,
      jsonb_build_object('capacity', 'PATIENT', 'channel', 'ABDM', 'bodyHash', p_body_hash), p_at);
  RETURN QUERY SELECT new_id, ref, true;
END $$;

-- ABDM revoked or expired the consent: closes any open mirror at once (any open status, not only ACTIVE). Idempotent on a closed one.
CREATE FUNCTION consent.close_external(p_id uuid, p_status text, p_at timestamptz)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = consent, pg_catalog AS $$
DECLARE a consent.consent_artefacts;
BEGIN
  IF p_status NOT IN ('REVOKED', 'EXPIRED') THEN RAISE EXCEPTION 'illegal transition % to %', 'CLOSE', p_status USING ERRCODE = 'CN002'; END IF;
  a := consent.lock_artefact(p_id);
  IF a.source <> 'ABDM' THEN RAISE EXCEPTION 'not an external artefact' USING ERRCODE = 'CN002'; END IF;
  IF a.status NOT IN ('REQUESTED', 'PATIENT_APPROVED', 'DOCTOR_APPROVED', 'ACTIVE') THEN RETURN a.status; END IF;
  UPDATE consent.consent_artefacts SET status = p_status, updated_at = p_at, closed_at = p_at WHERE id = p_id;
  PERFORM consent.append_event(p_id, p_status, a.status, p_status, 'patient', a.person_id, jsonb_build_object('source', 'ABDM'), p_at);
  RETURN p_status;
END $$;

GRANT EXECUTE ON FUNCTION consent.mirror_external(text, uuid, uuid, text, text, text[], timestamptz, jsonb, jsonb, text, timestamptz) TO nabd_exchange;
GRANT EXECUTE ON FUNCTION consent.close_external(uuid, text, timestamptz) TO nabd_exchange;

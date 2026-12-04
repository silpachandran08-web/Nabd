-- PLT-025: per-branch billing settings. A branch bills through the group's registration or its own; its state is recorded
-- so the group registration can be refused for a branch in another state.
-- NEEDS CA CHECK: the first two characters of a GSTIN being the state code is read here as a plain fact, not a rule to enforce
-- for other regions; it is applied for region IN only. No rate, threshold or registration rule is stated in the PLT-025 spec.
SET lock_timeout = '5s';

ALTER TABLE tenants ADD COLUMN IF NOT EXISTS branch_state_code text CHECK (branch_state_code IS NULL OR branch_state_code ~ '^[0-9]{2}$');

-- tax_registrations / legal_entities are not readable by the app role (V212). The owner of the brand sets the billing registration
-- of one branch; the caller names the owner account, the function re-checks that the branch belongs to that owner's brand.
-- Returns OK, NOT_FOUND, GROUP_GSTIN_MISSING, STATE_GSTIN_REQUIRED, GSTIN_STATE_MISMATCH or NO_LEGAL_ENTITY; any value but OK changes nothing.
CREATE FUNCTION owner_set_branch_billing(p_owner uuid, p_branch uuid, p_mode text, p_state text, p_gstin text)
RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public SET lock_timeout = '1s' AS $$
DECLARE
  v_brand uuid; v_reg uuid; v_gstin text; v_legal uuid;
BEGIN
  SELECT t.brand_id INTO v_brand FROM tenants t JOIN brands b ON b.id = t.brand_id WHERE t.id = p_branch AND b.owner_id = p_owner;
  IF v_brand IS NULL THEN RETURN 'NOT_FOUND'; END IF;
  -- the group registration: the earliest other clinic of the brand that has one
  SELECT r.id, r.gstin_or_vat_no, r.legal_entity_id INTO v_reg, v_gstin, v_legal
    FROM tenants t JOIN tax_registrations r ON r.id = t.tax_registration_id
   WHERE t.brand_id = v_brand AND t.id <> p_branch ORDER BY t.created_at, t.id LIMIT 1;
  IF p_mode = 'group' THEN
    IF v_reg IS NULL THEN RETURN 'GROUP_GSTIN_MISSING'; END IF;
    IF left(v_gstin, 2) IS DISTINCT FROM p_state THEN RETURN 'STATE_GSTIN_REQUIRED'; END IF;
  ELSE
    IF left(p_gstin, 2) IS DISTINCT FROM p_state THEN RETURN 'GSTIN_STATE_MISMATCH'; END IF;
    SELECT r.id INTO v_reg FROM tax_registrations r JOIN legal_entities le ON le.id = r.legal_entity_id
     WHERE le.owner_id = p_owner AND r.gstin_or_vat_no = p_gstin ORDER BY r.created_at LIMIT 1;
    IF v_reg IS NULL THEN
      IF v_legal IS NULL THEN SELECT le.id INTO v_legal FROM legal_entities le WHERE le.owner_id = p_owner ORDER BY le.created_at LIMIT 1; END IF;
      IF v_legal IS NULL THEN RETURN 'NO_LEGAL_ENTITY'; END IF;
      INSERT INTO tax_registrations (legal_entity_id, jurisdiction_code, gstin_or_vat_no, registered) VALUES (v_legal, 'IN', p_gstin, true) RETURNING id INTO v_reg;
    END IF;
  END IF;
  UPDATE tenants SET tax_registration_id = v_reg, branch_state_code = p_state WHERE id = p_branch;
  RETURN 'OK';
END $$;
SELECT nabd_adopt_definer_functions();

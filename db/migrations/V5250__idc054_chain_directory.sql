-- IDC-054 (CONS s7 M2): the group directory over the Person graph. The identity plane (its own database role, IDC-032) answers which
-- (clinic, patient) pairs belong to a Person who matches the search and has not opted out; this migration is the tenant side: the
-- pairs are checked here against the caller's own brand and region and the brand profile, and only demographics leave. Same rules
-- as PLT-024 (V3690): own brand + region only, profile DEMOGRAPHICS, never an opted-out, withdrawn, minor, guardian-held, demo or
-- merged patient (brand_directory_shareable). No new table and no new column in the tenant plane.
-- Every candidate read writes phi_read_log in the source clinic and in the searching clinic (purpose brand_directory_lookup, the
-- same rows PLT-024's directory log lists, so the patient's clinic sees "looked up by <branch>").
SET lock_timeout = '5s';

-- What the caller's clinic may do: whether the directory is on for its brand, whether p_actor passed the NB-041 email and mobile
-- verification (patient data is not reachable before), and this actor's lookups in the last minute.
CREATE FUNCTION exchange_chain_directory_state(p_actor uuid) RETURNS TABLE (enabled boolean, verified boolean, recent_attempts int)
  LANGUAGE sql STABLE SET search_path = public AS $$
  SELECT COALESCE(b.status = 'active' AND b.chain_sharing_profile = 'DEMOGRAPHICS', false),
         EXISTS (SELECT 1 FROM staff s WHERE s.id = p_actor AND s.tenant_id = mine.id AND s.email_verified AND s.mobile_verified),
         (SELECT count(*)::int FROM audit_log a
           WHERE a.tenant_id = mine.id AND a.actor_id = p_actor AND a.created_at > now() - interval '1 minute'
             AND a.action = 'exchange.chain_directory.searched')
    FROM tenants mine LEFT JOIN brands b ON b.id = mine.brand_id
   WHERE mine.id = app_tenant_id()
$$;

-- p_pairs: [{"tenantId": uuid, "patientId": uuid}] as the identity plane returned them. Anything that is not a shareable patient of a
-- sibling clinic (same brand, same region, active) is dropped without a trace, so a forged pair reveals nothing.
CREATE FUNCTION exchange_chain_directory_read(p_pairs jsonb, p_actor uuid, p_ip inet, p_request_id text)
RETURNS TABLE (source_tenant_id uuid, source_patient_id uuid, branch_label text, display_name text, dob date, sex text, phone text, mrn text)
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
#variable_conflict use_column
DECLARE
  me uuid := app_tenant_id();
  x record;
  s record;
  p record;
BEGIN
  IF me IS NULL OR p_actor IS NULL OR p_pairs IS NULL OR jsonb_typeof(p_pairs) <> 'array' THEN RETURN; END IF;
  IF NOT EXISTS (SELECT 1 FROM tenants mine JOIN brands b ON b.id = mine.brand_id
                  WHERE mine.id = me AND b.status = 'active' AND b.chain_sharing_profile = 'DEMOGRAPHICS') THEN
    RETURN;
  END IF;
  FOR x IN SELECT (e->>'tenantId')::uuid AS t, (e->>'patientId')::uuid AS pid FROM jsonb_array_elements(p_pairs) e LIMIT 50 LOOP
    SELECT sib.id, COALESCE(NULLIF(sib.branch_label, ''), sib.name) AS label INTO s
      FROM tenants mine JOIN tenants sib ON sib.brand_id = mine.brand_id AND sib.id <> mine.id
                                        AND sib.region_code = mine.region_code AND sib.status = 'active'
     WHERE mine.id = me AND sib.id = x.t;
    CONTINUE WHEN NOT FOUND;
    SELECT pt.id, pt.name, pt.dob, pt.gender, pt.phone, pt.mrn, pt.dob_year_only INTO p
      FROM patients pt WHERE pt.tenant_id = s.id AND pt.id = x.pid AND brand_directory_shareable(pt.tenant_id, pt.id);
    CONTINUE WHEN NOT FOUND;
    INSERT INTO phi_read_log (tenant_id, actor_type, actor_id, patient_id, resource_type, resource_id, endpoint, purpose_code, ip, request_id)
    VALUES (s.id, 'system', p_actor, p.id, 'brand_directory', me, '/v1/exchange/chain-directory/persons', 'brand_directory_lookup', p_ip, p_request_id),
           (me, 'staff', p_actor, substr(brand_pair_ref(s.id, me, p.id), 1, 32)::uuid, 'brand_directory', s.id, '/v1/exchange/chain-directory/persons', 'brand_directory_lookup', p_ip, p_request_id);
    source_tenant_id := s.id; source_patient_id := p.id; branch_label := s.label; display_name := p.name;
    dob := CASE WHEN p.dob_year_only THEN NULL ELSE p.dob END; sex := p.gender; phone := p.phone; mrn := p.mrn;
    RETURN NEXT;
  END LOOP;
END $$;

REVOKE ALL ON FUNCTION exchange_chain_directory_read(jsonb, uuid, inet, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION exchange_chain_directory_state(uuid) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION exchange_chain_directory_read(jsonb, uuid, inet, text) TO nabd_app;
    GRANT EXECUTE ON FUNCTION exchange_chain_directory_state(uuid) TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();

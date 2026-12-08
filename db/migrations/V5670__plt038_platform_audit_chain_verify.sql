SET lock_timeout = '5s';
-- PLT-038: the platform audit chain (audit_log.tenant_id NULL) can never be read by the app role under audit_log's tenant RLS,
-- so verify_audit_chain(NULL) from the app sees no rows and always reports "intact". These two SECURITY DEFINER functions
-- (adopted by nabd_definer below) let the nightly job and GET /v1/platform/audit-chain/status verify it, and read its tip so a
-- deleted trailing row can be compared with the newest signed checkpoint. They return only a row id / id+hash, never row content.

-- First bad row id of the platform chain, or NULL when intact. p_from_id NULL = whole chain; otherwise resumed at a checkpoint
-- exactly like verify_audit_chain_from (the checkpointed row is re-hashed and must still carry the signed hash).
CREATE FUNCTION verify_platform_audit_chain(p_from_id bigint, p_from_hash text) RETURNS bigint
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE
  r record;
  prev text := NULL;
  expected text;
BEGIN
  FOR r IN SELECT * FROM audit_log WHERE tenant_id IS NULL AND id >= coalesce(p_from_id, 0) ORDER BY id LOOP
    IF p_from_id IS NOT NULL AND r.id = p_from_id THEN
      prev := r.prev_hash;
    END IF;
    expected := CASE r.hash_v
        WHEN 1 THEN audit_row_hash(prev, r.tenant_id, r.actor_type, r.actor_id, r.actor_name,
            r.actor_role, r.ip_address, r.action, r.entity_type, r.entity_id, r.before, r.after, r.created_at)
        WHEN 2 THEN audit_row_hash_v2(prev, r.tenant_id, r.actor_type, r.actor_id, r.actor_name,
            r.actor_role, r.ip_address, r.action, r.entity_type, r.entity_id, r.before, r.after, r.created_at)
      END;
    IF r.prev_hash IS DISTINCT FROM prev OR r.row_hash IS DISTINCT FROM expected
       OR (p_from_id IS NOT NULL AND r.id = p_from_id AND r.row_hash IS DISTINCT FROM p_from_hash) THEN
      RETURN r.id;
    END IF;
    prev := r.row_hash;
  END LOOP;
  RETURN NULL;
END;
$$;

-- Newest row of the platform chain (no row = no result).
CREATE FUNCTION platform_audit_chain_tip() RETURNS TABLE (last_id bigint, last_hash text)
  LANGUAGE sql SECURITY DEFINER STABLE SET search_path = public, pg_temp AS $$
  SELECT id, row_hash FROM audit_log WHERE tenant_id IS NULL ORDER BY id DESC LIMIT 1;
$$;

DO $$ BEGIN
  REVOKE ALL ON FUNCTION verify_platform_audit_chain(bigint, text) FROM PUBLIC;
  REVOKE ALL ON FUNCTION platform_audit_chain_tip() FROM PUBLIC;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION verify_platform_audit_chain(bigint, text), platform_audit_chain_tip() TO nabd_app;
  END IF;
END $$;

SELECT nabd_adopt_definer_functions();

SET lock_timeout = '5s';
-- PLT-038 AC4: nightly incremental verify. One signed checkpoint (tenant, last_id, last_hash) per successful run that moved the
-- chain head; the next run walks only rows after the newest checkpoint (AuditChainSealer.verifyAll). Append-only for the app role.
-- The off-box copy with object lock and a KMS asymmetric signature is infrastructure (docs/runbooks/audit-chain-seals.md).
CREATE TABLE audit_chain_checkpoints (
  tenant_id   uuid NOT NULL,
  last_id     bigint NOT NULL,
  last_hash   text NOT NULL,
  verified_at timestamptz NOT NULL DEFAULT now(),
  signature   text NOT NULL,
  PRIMARY KEY (tenant_id, last_id)
);
SELECT enforce_tenant_rls('audit_chain_checkpoints');
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN REVOKE UPDATE, DELETE ON audit_chain_checkpoints FROM nabd_app; END IF;
END $$;

-- verify_audit_chain, resumed at a checkpoint: the checkpointed row is re-hashed and must still carry the signed hash, then every
-- later row is walked from it. Returns the first bad row id, or NULL when intact. Rows before the checkpoint are not re-walked.
-- shortcut: a checkpointed row that was deleted is not flagged here (archive removes old months legitimately); the monthly seal covers it.
CREATE FUNCTION verify_audit_chain_from(p_tenant_id uuid, p_from_id bigint, p_from_hash text) RETURNS bigint AS $$
DECLARE
  r record;
  prev text;
  expected text;
BEGIN
  FOR r IN SELECT * FROM audit_log WHERE tenant_id IS NOT DISTINCT FROM p_tenant_id AND id >= p_from_id ORDER BY id LOOP
    IF r.id = p_from_id THEN
      prev := r.prev_hash; -- the checkpointed row: its own link is the trusted start, its content and hash are re-checked
    END IF;
    expected := CASE r.hash_v
        WHEN 1 THEN audit_row_hash(prev, r.tenant_id, r.actor_type, r.actor_id, r.actor_name,
            r.actor_role, r.ip_address, r.action, r.entity_type, r.entity_id, r.before, r.after, r.created_at)
        WHEN 2 THEN audit_row_hash_v2(prev, r.tenant_id, r.actor_type, r.actor_id, r.actor_name,
            r.actor_role, r.ip_address, r.action, r.entity_type, r.entity_id, r.before, r.after, r.created_at)
      END;
    IF r.prev_hash IS DISTINCT FROM prev OR r.row_hash IS DISTINCT FROM expected
       OR (r.id = p_from_id AND r.row_hash IS DISTINCT FROM p_from_hash) THEN
      RETURN r.id;
    END IF;
    prev := r.row_hash;
  END LOOP;
  RETURN NULL;
END;
$$ LANGUAGE plpgsql;

SELECT nabd_adopt_definer_functions();

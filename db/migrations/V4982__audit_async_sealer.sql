SET lock_timeout = '5s';
-- OPS-067 (DP-05 next step, OPS-067.2): optional asynchronous audit sealer, OFF by default.
-- Today every audited write locks its tenant's audit_chain_heads row until the business transaction commits (V1380), so audited writes in
-- one tenant queue behind each other. With `nabd.audit_async = 'on'` (ALTER ROLE nabd_app SET nabd.audit_async = 'on'; new connections)
-- the trigger instead parks the row, unchained, in audit_log_pending inside the business transaction (no lock, nothing to wait for), and
-- the one sealer (AuditAsyncSealer, ShedLock) moves rows into audit_log in arrival order through audit_seal_pending(): the ordinary chain
-- trigger then chains them, so verify_audit_chain semantics, hash formula and checkpoints are unchanged. created_at is the original
-- write time. Platform-chain rows (tenant_id NULL) are always chained synchronously. A row is in audit_log only once sealed
-- (seconds); the nightly verify and monthly seal see sealed rows only.

CREATE TABLE audit_log_pending (
  id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  tenant_id   uuid NOT NULL,
  actor_type  text NOT NULL,
  actor_id    uuid,
  actor_name  text NOT NULL,
  actor_role  text NOT NULL,
  ip_address  inet,
  action      text NOT NULL,
  entity_type text NOT NULL,
  entity_id   uuid,
  before      jsonb,
  after       jsonb,
  created_at  timestamptz NOT NULL,
  enqueued_at timestamptz NOT NULL DEFAULT now(),
  failed_at   timestamptz,  -- set by audit_seal_pending when this row cannot be sealed; it stays parked (no loss) and the backlog alert fires
  failed_sqlstate text      -- SQLSTATE only: the error text can carry the row's content (PHI)
);
SELECT enforce_tenant_rls('audit_log_pending');
-- Trigger-only for the app role: it can neither read nor change parked rows (the SECURITY DEFINER trigger and sealer do).
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN REVOKE ALL ON audit_log_pending FROM nabd_app; END IF;
END $$;

CREATE OR REPLACE FUNCTION audit_log_chain() RETURNS trigger
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE
  k uuid := coalesce(NEW.tenant_id, '00000000-0000-0000-0000-000000000000');
  prev text;
  lid bigint;
  lhash text;
BEGIN
  IF NEW.tenant_id IS NOT NULL AND coalesce(current_setting('nabd.audit_async', true), '') = 'on'
     AND coalesce(current_setting('nabd.audit_sealing', true), '') <> 'on' THEN
    INSERT INTO audit_log_pending (tenant_id, actor_type, actor_id, actor_name, actor_role, ip_address, action, entity_type,
                                   entity_id, before, after, created_at)
    VALUES (NEW.tenant_id, NEW.actor_type, NEW.actor_id, NEW.actor_name, NEW.actor_role, NEW.ip_address, NEW.action,
            NEW.entity_type, NEW.entity_id, NEW.before, NEW.after, NEW.created_at);
    RETURN NULL;
  END IF;
  SELECT last_hash INTO prev FROM audit_chain_heads WHERE tenant_id = k FOR UPDATE;
  IF NOT FOUND THEN
    IF NEW.tenant_id IS NULL THEN
      SELECT id, row_hash INTO lid, lhash FROM audit_log WHERE tenant_id IS NULL ORDER BY id DESC LIMIT 1;
    ELSE
      SELECT id, row_hash INTO lid, lhash FROM audit_log WHERE tenant_id = NEW.tenant_id ORDER BY id DESC LIMIT 1;
    END IF;
    INSERT INTO audit_chain_heads (tenant_id, last_id, last_hash) VALUES (k, coalesce(lid, 0), coalesce(lhash, ''))
      ON CONFLICT (tenant_id) DO NOTHING;
    SELECT last_hash INTO STRICT prev FROM audit_chain_heads WHERE tenant_id = k FOR UPDATE;
  END IF;
  NEW.id := nextval(pg_get_serial_sequence('public.audit_log', 'id'));
  NEW.hash_v := 2;
  NEW.prev_hash := NULLIF(prev, '');
  NEW.row_hash := audit_row_hash_v2(NEW.prev_hash, NEW.tenant_id, NEW.actor_type, NEW.actor_id, NEW.actor_name,
      NEW.actor_role, NEW.ip_address, NEW.action, NEW.entity_type, NEW.entity_id, NEW.before, NEW.after,
      NEW.created_at);
  UPDATE audit_chain_heads SET last_id = NEW.id, last_hash = NEW.row_hash, updated_at = now() WHERE tenant_id = k;
  RETURN NEW;
END;
$$;

-- Moves up to p_limit parked rows (oldest first) into audit_log, where the chain trigger chains them. One caller at a time (ShedLock);
-- SKIP LOCKED keeps a second caller harmless. Returns rows sealed.
CREATE FUNCTION audit_seal_pending(p_limit int) RETURNS int LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE
  r record;
  n int := 0;
BEGIN
  IF p_limit IS NULL OR p_limit < 1 OR p_limit > 10000 THEN
    RAISE EXCEPTION 'audit_seal_pending: batch size must be 1..10000' USING ERRCODE = 'invalid_parameter_value';
  END IF;
  PERFORM set_config('nabd.audit_sealing', 'on', true);
  FOR r IN SELECT * FROM audit_log_pending WHERE failed_at IS NULL ORDER BY id LIMIT p_limit FOR UPDATE SKIP LOCKED LOOP
    BEGIN -- one row per subtransaction: a row that cannot be sealed is marked failed and skipped, it never stalls the batch
      INSERT INTO audit_log (tenant_id, actor_type, actor_id, actor_name, actor_role, ip_address, action, entity_type,
                             entity_id, before, after, created_at)
      VALUES (r.tenant_id, r.actor_type, r.actor_id, r.actor_name, r.actor_role, r.ip_address, r.action, r.entity_type,
              r.entity_id, r.before, r.after, r.created_at);
      DELETE FROM audit_log_pending WHERE id = r.id;
      n := n + 1;
    EXCEPTION WHEN OTHERS THEN
      UPDATE audit_log_pending SET failed_at = now(), failed_sqlstate = SQLSTATE WHERE id = r.id;
    END;
  END LOOP;
  PERFORM set_config('nabd.audit_sealing', 'off', true);
  RETURN n;
END;
$$;

-- Backlog size and age of the oldest parked row, for the gauges and the alert.
CREATE FUNCTION audit_pending_status() RETURNS TABLE (pending bigint, oldest_seconds double precision)
  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS $$
  SELECT count(*), coalesce(extract(epoch FROM now() - min(enqueued_at)), 0)::double precision FROM audit_log_pending
$$;

REVOKE ALL ON FUNCTION audit_seal_pending(int) FROM PUBLIC;
REVOKE ALL ON FUNCTION audit_pending_status() FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION audit_seal_pending(int) TO nabd_app;
    GRANT EXECUTE ON FUNCTION audit_pending_status() TO nabd_app;
  END IF;
END $$;

SELECT nabd_adopt_definer_functions();

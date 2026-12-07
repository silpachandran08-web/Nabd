SET lock_timeout = '5s';
-- OPS-069 (DP-11, MF-65, SEC-28): outbox_events (weekly), sessions, login_attempts and whatsapp_messages (monthly) become RANGE
-- partitions of their time column, and expired partitions are dropped whole instead of being deleted row by row.
-- Design, lock cost, online conversion plan and rollback: docs/architecture/high-churn-partitioning.md.
--
-- Native partitioning, not pg_partman: the extension is not in the test image (postgres:16-alpine); same choice as OPS-068 (V3671).
-- Shape per table T:  T (partitioned parent, owner nabd_definer, same columns/checks/FKs/indexes/triggers/RLS/grants, PK and every
--                       UNIQUE gain the time column), T_yYYYYmMM / T_yYYYYwWW (one per UTC month/ISO week, created ahead), T_default
--                       (never loses a row if a period was not created in time).
-- The old table is DROPPED at the end of the same transaction, after every row was copied and compared. Deliberate, and unlike OPS-068's
-- audit_log_unpartitioned: these four tables hold phone numbers, IP addresses, user agents, refresh-token hashes and event payloads, and a
-- kept copy would sit outside erasure (PLT-048), retention (PLT-049) and the age-drop. Nothing else can see it (it is renamed in the
-- transaction), so no running code is cut off (MIG-007 guards that case). Rollback is the backup or Neon branch taken before the deploy.
-- Cost of the conversion: ONE transaction under ACCESS EXCLUSIVE on the four tables that copies every row. A table over 256 MB is refused:
-- run the online conversion of the design document first; the migration then finds the table partitioned and only installs functions.
-- Lost by design: a UNIQUE that does not contain the partition key cannot exist. sessions.token_hash and whatsapp_messages.wamid
-- are unique per (value, created_at) from now on (a 256-bit hash and Meta's message id do not repeat; lookups by value probe every
-- partition). outbox_events.id and login_attempts.id stay unique in practice (one identity sequence), not by constraint.

-- period configuration: table -> time column, period, how far ahead the job creates, null arm of its RLS policies
CREATE OR REPLACE FUNCTION partition_config(p_table text)
  RETURNS TABLE (key text, unit text, ahead interval, null_arm text)
  LANGUAGE sql IMMUTABLE AS $$
  SELECT c.key, c.unit, c.ahead, c.null_arm
    FROM (VALUES ('outbox_events', 'created_at', 'week', interval '5 weeks', 'none'),
                 ('sessions', 'created_at', 'month', interval '3 months', 'none'),
                 ('login_attempts', 'attempted_at', 'month', interval '3 months', 'rw'),
                 ('whatsapp_messages', 'created_at', 'month', interval '3 months', 'none')) AS c(tbl, key, unit, ahead, null_arm)
   WHERE c.tbl = p_table
$$;

-- Creates every period that overlaps [p_from, p_to] (default: now to now + the table's lead). Idempotent. Returns how many were
-- created. A period is built as a standalone table and ATTACHed: that takes SHARE UPDATE EXCLUSIVE on the parent, so writers do not
-- wait (CREATE TABLE ... PARTITION OF would take ACCESS EXCLUSIVE). A period whose rows already sit in the default partition is
-- skipped with a warning (Postgres refuses to create it); the maintenance job alerts on rows in the default partition.
CREATE OR REPLACE FUNCTION partition_ensure(p_table text, p_from timestamptz DEFAULT now(), p_to timestamptz DEFAULT NULL) RETURNS int
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public SET lock_timeout = '5s' AS $$
DECLARE
  cfg  record;
  step interval;
  lo   timestamptz;
  hi   timestamptz;
  stop timestamptz;
  part text;
  ix   record;
  stuck boolean;
  n    int := 0;
BEGIN
  SELECT * INTO cfg FROM partition_config(p_table);
  IF NOT FOUND THEN
    RAISE EXCEPTION 'partition_ensure: % is not a partitioned high-churn table', p_table USING ERRCODE = '22023';
  END IF;
  IF (SELECT relkind FROM pg_class WHERE oid = to_regclass('public.' || p_table)) IS DISTINCT FROM 'p' THEN
    RETURN 0;  -- not converted yet (online conversion pending): nothing to maintain
  END IF;
  step := CASE cfg.unit WHEN 'week' THEN interval '1 week' ELSE interval '1 month' END;
  stop := COALESCE(p_to, now() + cfg.ahead);
  lo := date_trunc(cfg.unit, p_from AT TIME ZONE 'UTC') AT TIME ZONE 'UTC';  -- UTC boundaries whatever the session TimeZone
  WHILE lo <= stop LOOP
    hi := ((lo AT TIME ZONE 'UTC') + step) AT TIME ZONE 'UTC';
    part := p_table || '_y' || CASE cfg.unit WHEN 'week' THEN to_char(lo AT TIME ZONE 'UTC', 'IYYY') || 'w' || to_char(lo AT TIME ZONE 'UTC', 'IW')
                                              ELSE to_char(lo AT TIME ZONE 'UTC', 'YYYY') || 'm' || to_char(lo AT TIME ZONE 'UTC', 'MM') END;
    stuck := false;
    IF to_regclass(part) IS NULL AND to_regclass(p_table || '_default') IS NOT NULL THEN
      EXECUTE format('SELECT EXISTS (SELECT 1 FROM %I WHERE %I >= %L AND %I < %L)', p_table || '_default', cfg.key, lo, cfg.key, hi) INTO stuck;
    END IF;
    IF to_regclass(part) IS NOT NULL THEN
      NULL;
    ELSIF stuck THEN
      RAISE WARNING 'OPS-069: % not created, %_default already holds rows of that period', part, p_table;
    ELSE
      EXECUTE format('CREATE TABLE %I (LIKE %I INCLUDING DEFAULTS INCLUDING CONSTRAINTS)', part, p_table);
      PERFORM enforce_tenant_rls(part::regclass, cfg.null_arm);
      IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
        EXECUTE format('REVOKE ALL ON %I FROM nabd_app', part);  -- rows are reached only through the parent
      END IF;
      IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_reports') THEN
        EXECUTE format('REVOKE ALL ON %I FROM nabd_reports', part);
      END IF;
      EXECUTE format('ALTER TABLE %I ATTACH PARTITION %I FOR VALUES FROM (%L) TO (%L)', p_table, part, lo, hi);
      -- idx_sessions_expires_at -> idx_sessions_expires_at_y2026m12: plans and plan pins name the parent's index
      FOR ix IN SELECT c.relname AS leaf, r.relname AS root
                  FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                  JOIN pg_inherits h ON h.inhrelid = i.indexrelid
                  JOIN pg_class r ON r.oid = h.inhparent
                 WHERE i.indrelid = part::regclass
      LOOP
        EXECUTE format('ALTER INDEX %I RENAME TO %I', ix.leaf, ix.root || substr(part, length(p_table) + 1));
      END LOOP;
      n := n + 1;
    END IF;
    lo := hi;
  END LOOP;
  RETURN n;
END $$;

-- Is the partition free of anything that must outlive its age? Called by partition_drop_expired twice: once without a lock, once
-- under the parent's lock. outbox_events: no pending or processing row (an undelivered event is never dropped, however old).
-- sessions: no row that expires or was revoked at or after the cutoff (a live session is never dropped). whatsapp_messages: no row
-- under a legal hold (PLT-049, same predicate as purge_whatsapp_messages); a held partition stays online, nothing archives it yet.
CREATE OR REPLACE FUNCTION partition_droppable(p_table text, p_part text, p_cutoff timestamptz) RETURNS boolean
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE
  blocked boolean;
BEGIN
  CASE p_table
    WHEN 'outbox_events' THEN
      EXECUTE format('SELECT EXISTS (SELECT 1 FROM %I WHERE status IN (''pending'', ''processing''))', p_part) INTO blocked;
    WHEN 'sessions' THEN
      EXECUTE format('SELECT EXISTS (SELECT 1 FROM %I WHERE expires_at >= $1 OR revoked_at >= $1)', p_part) INTO blocked USING p_cutoff;
    WHEN 'whatsapp_messages' THEN
      EXECUTE format('SELECT EXISTS (SELECT 1 FROM %I m JOIN legal_holds h ON h.tenant_id = m.tenant_id AND h.released_at IS NULL '
                     || 'AND (h.scope = ''tenant'' OR (h.patient_id IS NOT NULL AND h.patient_id = m.patient_id)))', p_part) INTO blocked;
    WHEN 'login_attempts' THEN
      blocked := false;
    ELSE
      RAISE EXCEPTION 'partition_droppable: % is not a partitioned high-churn table', p_table USING ERRCODE = '22023';
  END CASE;
  RETURN NOT blocked;
END $$;

-- Drops the OLDEST expired partition that is droppable and returns its name; NULL when there is none (the job calls again until
-- NULL, one partition per call so the parent's lock is held for one detach, not for a loop). A partition is expired when its whole
-- range ends at or before p_now - p_keep. The default partition is never dropped. Gives up (NULL) when the lock is not free in 5 s.
CREATE OR REPLACE FUNCTION partition_drop_expired(p_table text, p_keep interval, p_now timestamptz DEFAULT now()) RETURNS text
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public SET lock_timeout = '5s' AS $$
DECLARE
  parent regclass := to_regclass('public.' || p_table);
  cutoff timestamptz := p_now - p_keep;
  cand   record;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM partition_config(p_table)) THEN
    RAISE EXCEPTION 'partition_drop_expired: % is not a partitioned high-churn table', p_table USING ERRCODE = '22023';
  END IF;
  IF p_keep < interval '1 day' THEN
    RAISE EXCEPTION 'partition_drop_expired: retention below one day refused' USING ERRCODE = '22023';
  END IF;
  IF (SELECT relkind FROM pg_class WHERE oid = parent) IS DISTINCT FROM 'p' THEN
    RETURN NULL;
  END IF;
  FOR cand IN
    SELECT c.relname::text AS part,
           substring(pg_get_expr(c.relpartbound, c.oid) FROM 'TO \(''([^'']+)''\)')::timestamptz AS hi
      FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
     WHERE i.inhparent = parent AND c.relname ~ ('^' || p_table || '_y[0-9]{4}[mw][0-9]{2}$')
     ORDER BY 2
  LOOP
    EXIT WHEN cand.hi > cutoff;
    IF NOT partition_droppable(p_table, cand.part, cutoff) THEN
      RAISE NOTICE 'OPS-069: % is past retention but holds rows that must stay; kept', cand.part;
      CONTINUE;
    END IF;
    BEGIN
      EXECUTE format('LOCK TABLE %I IN ACCESS EXCLUSIVE MODE', p_table);
    EXCEPTION WHEN lock_not_available THEN
      RAISE NOTICE 'OPS-069: % not dropped, % is busy; next run', cand.part, p_table;
      RETURN NULL;
    END;
    IF NOT partition_droppable(p_table, cand.part, cutoff) THEN  -- a row changed between the check and the lock
      RETURN NULL;
    END IF;
    EXECUTE format('ALTER TABLE %I DETACH PARTITION %I', p_table, cand.part);
    EXECUTE format('DROP TABLE %I', cand.part);
    RETURN cand.part;
  END LOOP;
  RETURN NULL;
END $$;

-- Rows that fell into the default partition (a period was missing). The job logs a warning when this is above zero.
CREATE OR REPLACE FUNCTION partition_default_rows(p_table text) RETURNS bigint
  LANGUAGE plpgsql SECURITY DEFINER STABLE SET search_path = public AS $$
DECLARE
  n bigint := 0;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM partition_config(p_table)) THEN
    RAISE EXCEPTION 'partition_default_rows: % is not a partitioned high-churn table', p_table USING ERRCODE = '22023';
  END IF;
  IF to_regclass('public.' || p_table || '_default') IS NOT NULL THEN
    EXECUTE format('SELECT count(*) FROM %I', p_table || '_default') INTO n;
  END IF;
  RETURN n;
END $$;

REVOKE ALL ON FUNCTION partition_droppable(text, text, timestamptz) FROM PUBLIC;  -- partition_config is a pure lookup table: it stays callable
REVOKE ALL ON FUNCTION partition_ensure(text, timestamptz, timestamptz), partition_drop_expired(text, interval, timestamptz),
                       partition_default_rows(text) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION partition_ensure(text, timestamptz, timestamptz), partition_drop_expired(text, interval, timestamptz),
                              partition_default_rows(text) TO nabd_app;
  END IF;
END $$;

-- Conversion. Idempotent: a table that is already partitioned (online conversion) is skipped.
DO $$
DECLARE
  cfg        record;
  t          regclass;
  old_t      regclass;
  legacy     text;
  k          record;
  n_old      bigint;
  n_new      bigint;
  sum_old    numeric;
  sum_new    numeric;
  min_key    timestamptz;
  cols       text;
  idx_defs   text[];
  key_defs   text[];
  fk_defs    text[];
  trg_defs   text[];
  acl_defs   text[];
  post_defs  text[];  -- functions and views that named the old row type, recreated after the swap, with their grants
  seq        text;
  seq_last   bigint;
  seq_called boolean;
  id_col     text;
  stmt       text;
  to_definer boolean := EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_definer') AND pg_has_role(current_user, 'nabd_definer', 'MEMBER');
BEGIN
  FOR cfg IN SELECT v.tbl, c.* FROM (VALUES ('outbox_events'), ('sessions'), ('login_attempts'), ('whatsapp_messages')) AS v(tbl),
                  LATERAL partition_config(v.tbl) c LOOP
    t := to_regclass('public.' || cfg.tbl);
    IF (SELECT relkind FROM pg_class WHERE oid = t) = 'p' THEN
      RAISE NOTICE 'OPS-069: % is already partitioned (online conversion); nothing to convert', cfg.tbl;
      CONTINUE;
    END IF;
    IF pg_total_relation_size(t) > 268435456 THEN
      RAISE EXCEPTION 'OPS-069: % is %: too large to rewrite inside a migration. Run the online conversion in docs/architecture/high-churn-partitioning.md first.',
        cfg.tbl, pg_size_pretty(pg_total_relation_size(t));
    END IF;
    IF EXISTS (SELECT 1 FROM pg_index i WHERE i.indrelid = t AND i.indisunique
                  AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = i.indexrelid)) THEN
      RAISE EXCEPTION 'OPS-069: % has a unique index outside a constraint; give it the partition key by hand before converting', cfg.tbl;
    END IF;
    legacy := cfg.tbl || '_unpartitioned';
    LOCK TABLE public.outbox_events, public.sessions, public.login_attempts, public.whatsapp_messages IN ACCESS EXCLUSIVE MODE;
    -- no write may land between the copy and the swap (the four are locked together: one short window, not four)

    -- what the old table has that the new one must have again: read it all before anything is renamed
    SELECT array_agg(pg_get_indexdef(i.indexrelid) ORDER BY ic.relname) INTO idx_defs
      FROM pg_index i JOIN pg_class ic ON ic.oid = i.indexrelid
     WHERE i.indrelid = t AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = i.indexrelid);
    SELECT array_agg(format('ALTER TABLE %I ADD CONSTRAINT %I %s (%s, %I)', cfg.tbl, c.conname,
                            CASE c.contype WHEN 'p' THEN 'PRIMARY KEY' ELSE 'UNIQUE' END,
                            (SELECT string_agg(quote_ident(a.attname), ', ' ORDER BY x.ord)
                               FROM unnest(c.conkey) WITH ORDINALITY x(attnum, ord) JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = x.attnum),
                            cfg.key) ORDER BY c.contype DESC, c.conname) INTO key_defs
      FROM pg_constraint c WHERE c.conrelid = t AND c.contype IN ('p', 'u');
    SELECT array_agg(format('ALTER TABLE %I ADD CONSTRAINT %I %s', cfg.tbl, c.conname, pg_get_constraintdef(c.oid)) ORDER BY c.conname) INTO fk_defs
      FROM pg_constraint c WHERE c.conrelid = t AND c.contype = 'f';
    SELECT array_agg(pg_get_triggerdef(tg.oid) ORDER BY tg.tgname) INTO trg_defs
      FROM pg_trigger tg WHERE tg.tgrelid = t AND NOT tg.tgisinternal;
    SELECT array_agg(format('GRANT %s ON %I TO %s', a.privilege_type, cfg.tbl, a.grantee::regrole::text) ORDER BY a.grantee, a.privilege_type) INTO acl_defs
      FROM pg_class r, aclexplode(r.relacl) a WHERE r.oid = t AND a.grantee <> r.relowner AND a.grantee <> 0;
    SELECT a.attname INTO id_col FROM pg_attribute a WHERE a.attrelid = t AND a.attidentity <> '' AND NOT a.attisdropped;
    IF id_col IS NOT NULL THEN
      seq := pg_get_serial_sequence('public.' || cfg.tbl, id_col);
      EXECUTE format('SELECT last_value, is_called FROM %s', seq) INTO seq_last, seq_called;
    END IF;

    -- a function that returns the old row type (claim_outbox_events, find_session_by_token_hash) or a view over the old table
    -- would silently keep pointing at the renamed copy: drop each now, re-create it from its own definition after the swap
    post_defs := ARRAY[]::text[];
    FOR k IN SELECT p.oid, p.oid::regprocedure::text AS sig, pg_get_functiondef(p.oid) AS def, p.proacl
               FROM pg_proc p JOIN pg_class tt ON tt.reltype = p.prorettype WHERE tt.oid = t ORDER BY p.oid LOOP
      post_defs := post_defs || k.def;
      IF k.proacl IS NOT NULL THEN
        post_defs := post_defs || format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', k.sig);
        post_defs := post_defs || ARRAY(SELECT format('GRANT %s ON FUNCTION %s TO %s', a.privilege_type, k.sig,
                                                      CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE a.grantee::regrole::text END)
                                          FROM aclexplode(k.proacl) a WHERE a.grantee <> (SELECT proowner FROM pg_proc WHERE oid = k.oid));
      END IF;
      EXECUTE format('DROP FUNCTION %s', k.sig);
    END LOOP;
    FOR k IN SELECT DISTINCT c.oid, c.relname::text AS name, c.reloptions, c.relacl
               FROM pg_depend d JOIN pg_rewrite r ON r.oid = d.objid JOIN pg_class c ON c.oid = r.ev_class
              WHERE d.refobjid = t AND c.relkind = 'v' AND c.oid <> t LOOP
      post_defs := post_defs || format('CREATE VIEW %I%s AS %s', k.name,
                                       CASE WHEN k.reloptions IS NULL THEN '' ELSE ' WITH (' || array_to_string(k.reloptions, ', ') || ')' END,
                                       pg_get_viewdef(k.oid, true));
      post_defs := post_defs || ARRAY(SELECT format('GRANT %s ON %I TO %s', a.privilege_type, k.name, a.grantee::regrole::text)
                                        FROM aclexplode(k.relacl) a WHERE a.grantee <> (SELECT relowner FROM pg_class WHERE oid = k.oid) AND a.grantee <> 0);
      EXECUTE format('DROP VIEW %I', k.name);
    END LOOP;

    -- the old table keeps its rows, policies and triggers under new names until the end; every name that lives in the schema namespace moves
    EXECUTE format('ALTER TABLE %I RENAME TO %I', cfg.tbl, legacy);
    old_t := to_regclass('public.' || legacy);
    IF seq IS NOT NULL THEN
      EXECUTE format('ALTER SEQUENCE %s RENAME TO %I', seq, legacy || '_' || id_col || '_seq');
    END IF;
    FOR k IN SELECT c.conname::text AS name FROM pg_constraint c WHERE c.conrelid = old_t AND c.contype IN ('p', 'u') LOOP
      EXECUTE format('ALTER TABLE %I RENAME CONSTRAINT %I TO %I', legacy, k.name, k.name || '_unpartitioned');
    END LOOP;
    FOR k IN SELECT ic.relname::text AS name FROM pg_index i JOIN pg_class ic ON ic.oid = i.indexrelid
              WHERE i.indrelid = old_t AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = i.indexrelid) LOOP
      EXECUTE format('ALTER INDEX %I RENAME TO %I', k.name, k.name || '_unpartitioned');
    END LOOP;

    EXECUTE format('ALTER TABLE %I NO FORCE ROW LEVEL SECURITY', legacy);  -- the migrator owns it but has no BYPASSRLS: let the copy see every row
    EXECUTE format('SELECT min(%I) FROM %I', cfg.key, legacy) INTO min_key;

    -- same columns in the same order, defaults, checks and identity; the primary key and every unique gain the partition key
    EXECUTE format('CREATE TABLE %I (LIKE %I INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING IDENTITY INCLUDING GENERATED) PARTITION BY RANGE (%I)',
                   cfg.tbl, legacy, cfg.key);
    FOREACH stmt IN ARRAY COALESCE(key_defs, ARRAY[]::text[]) LOOP EXECUTE stmt; END LOOP;
    FOREACH stmt IN ARRAY COALESCE(fk_defs, ARRAY[]::text[]) LOOP EXECUTE stmt; END LOOP;
    FOREACH stmt IN ARRAY COALESCE(idx_defs, ARRAY[]::text[]) LOOP EXECUTE stmt; END LOOP;
    EXECUTE format('CREATE TABLE %I PARTITION OF %I DEFAULT', cfg.tbl || '_default', cfg.tbl);
    PERFORM enforce_tenant_rls((cfg.tbl || '_default')::regclass, cfg.null_arm);
    PERFORM partition_ensure(cfg.tbl, COALESCE(min_key, now()), now() + cfg.ahead);

    -- rows as they are (ids, timestamps): the triggers are not on the new table yet, so nothing is re-stamped or re-notified
    SELECT string_agg(quote_ident(a.attname), ', ' ORDER BY a.attnum) INTO cols
      FROM pg_attribute a WHERE a.attrelid = old_t AND a.attnum > 0 AND NOT a.attisdropped;
    EXECUTE format('INSERT INTO %I (%s) OVERRIDING SYSTEM VALUE SELECT %s FROM %I ORDER BY %I', cfg.tbl, cols, cols, legacy, cfg.key);
    EXECUTE format('SELECT count(*), COALESCE(sum(hashtextextended(o::text, 0)::numeric), 0) FROM %I o', legacy) INTO n_old, sum_old;
    EXECUTE format('SELECT count(*), COALESCE(sum(hashtextextended(o::text, 0)::numeric), 0) FROM %I o', cfg.tbl) INTO n_new, sum_new;
    IF n_old <> n_new OR sum_old <> sum_new THEN
      RAISE EXCEPTION 'OPS-069: copy check failed for % (% rows before, % after)', cfg.tbl, n_old, n_new;
    END IF;
    IF id_col IS NOT NULL THEN
      PERFORM setval(pg_get_serial_sequence('public.' || cfg.tbl, id_col), seq_last, seq_called);
    END IF;

    FOREACH stmt IN ARRAY COALESCE(trg_defs, ARRAY[]::text[]) LOOP EXECUTE stmt; END LOOP;  -- row triggers are cloned onto every partition
    PERFORM enforce_tenant_rls(cfg.tbl::regclass, cfg.null_arm);  -- the parent's policies; every partition has its own forced ones too

    -- grants: the parent gets exactly the old table's; the partitions are closed to the API roles
    FOREACH stmt IN ARRAY COALESCE(acl_defs, ARRAY[]::text[]) LOOP EXECUTE stmt; END LOOP;
    FOR k IN SELECT r.rolname::text AS role FROM pg_roles r WHERE r.rolname IN ('nabd_app', 'nabd_reports') LOOP
      FOR stmt IN SELECT c.inhrelid::regclass::text FROM pg_inherits c WHERE c.inhparent = cfg.tbl::regclass LOOP
        EXECUTE format('REVOKE ALL ON %s FROM %I', stmt, k.role);
      END LOOP;
    END LOOP;

    -- adding or detaching a partition needs the owner of the parent, and the runtime caller is a SECURITY DEFINER function
    IF to_definer THEN
      EXECUTE format('ALTER TABLE %I OWNER TO nabd_definer', cfg.tbl);
      FOR stmt IN SELECT c.inhrelid::regclass::text FROM pg_inherits c WHERE c.inhparent = cfg.tbl::regclass LOOP
        EXECUTE format('ALTER TABLE %s OWNER TO nabd_definer', stmt);
      END LOOP;
    END IF;

    FOREACH stmt IN ARRAY post_defs LOOP EXECUTE stmt; END LOOP;
    EXECUTE format('DROP TABLE %I', legacy);  -- copied and compared above; see the header
    seq := NULL; id_col := NULL;
  END LOOP;
END $$;

SELECT nabd_adopt_definer_functions();

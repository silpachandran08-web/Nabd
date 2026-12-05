SET lock_timeout = '5s';
-- OPS-006: the NOT NULL step. change_seq_finalize() is idempotent and run as the migration owner (it issues ALTER TABLE): for each synced
-- table with no NULL change_seq left it VALIDATEs the CHECK from V4980 (share-update-exclusive lock, readers and writers keep going),
-- sets NOT NULL (the validated CHECK makes that a catalogue-only change) and drops the CHECK. A table that still has NULL rows fails the VALIDATE and is left
-- alone, so it is safe to run before, during and after the backfill. Returns the tables that are now NOT NULL.
-- This migration calls it once (a fresh or already-backfilled database finishes here); after the backfill job on an existing database
-- run `SELECT change_seq_finalize();` as the migration owner again (docs/runbooks/change-seq-backfill.md).
CREATE FUNCTION change_seq_finalize() RETURNS text[] LANGUAGE plpgsql AS $$
DECLARE
  t text;
  done text[] := '{}';
BEGIN
  FOREACH t IN ARRAY ARRAY['queue_entries', 'appointments', 'invoices', 'prescriptions', 'vitals', 'waitlist_entries',
                           'procedure_orders', 'administration_orders', 'patients'] LOOP
    IF EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid = t::regclass AND a.attname = 'change_seq' AND a.attnotnull) THEN
      done := done || t;
      CONTINUE;
    END IF;
    -- VALIDATE scans every row regardless of RLS (a SELECT here would see no tenant under FORCE RLS), and fails while a NULL is left.
    BEGIN
      EXECUTE format('ALTER TABLE %I VALIDATE CONSTRAINT %I', t, t || '_change_seq_nn');
    EXCEPTION WHEN check_violation THEN
      CONTINUE;
    END;
    EXECUTE format('ALTER TABLE %I ALTER COLUMN change_seq SET NOT NULL', t);
    EXECUTE format('ALTER TABLE %I DROP CONSTRAINT %I', t, t || '_change_seq_nn');
    done := done || t;
  END LOOP;
  RETURN done;
END;
$$;
REVOKE ALL ON FUNCTION change_seq_finalize() FROM PUBLIC;

SELECT change_seq_finalize();

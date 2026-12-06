SET lock_timeout = '5s';
-- OPS-006 (DP-19): finish the change_seq roll-out that V2603 started. Rows nobody has touched since V2603 still have change_seq NULL
-- (readers treat NULL as 0). This migration adds the machinery for a batched, online backfill; ChangeSeqBackfillJob runs it per tenant
-- and V4981's change_seq_finalize() then validates and sets NOT NULL once no NULL is left.
--
-- Backfill mode = SET LOCAL nabd.change_seq_backfill = 'on' (set by change_seq_backfill_batch only): on UPDATE the trigger gives a row that
-- has no change_seq the next sequence value, keeps an existing one, and leaves updated_at alone (the row did not change).

CREATE OR REPLACE FUNCTION set_change_seq() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'UPDATE' AND coalesce(current_setting('nabd.change_seq_backfill', true), '') = 'on' THEN
    NEW.change_seq := coalesce(OLD.change_seq, nextval('change_seq_global'));
    NEW.updated_at := OLD.updated_at;
    RETURN NEW;
  END IF;
  IF TG_OP = 'UPDATE' AND coalesce(current_setting('nabd.skip_updated_at', true), '') = 'on' THEN
    NEW.change_seq := coalesce(OLD.change_seq, nextval('change_seq_global')); -- an unnumbered row would fail the NOT VALID check below
    RETURN NEW;
  END IF;
  NEW.change_seq := nextval('change_seq_global');
  IF TG_OP = 'UPDATE' THEN
    NEW.updated_at := now();
  END IF;
  RETURN NEW;
END;
$$;

-- Signed prescriptions are immutable (V51). The backfill must still be able to number them, so the guard first lets one UPDATE through:
-- backfill mode, change_seq was NULL, and every other column is byte-for-byte unchanged. Everything else keeps the V4930/V3930 rule: a
-- change that touches only the routing columns (CLN-025) or only the sensitivity label (IDC-028) passes, any other change raises.
CREATE OR REPLACE FUNCTION prescriptions_signed_is_final() RETURNS trigger AS $$
BEGIN
  IF OLD.status = 'signed' THEN
    IF coalesce(current_setting('nabd.change_seq_backfill', true), '') = 'on' AND OLD.change_seq IS NULL
       AND (to_jsonb(NEW) - 'change_seq') = (to_jsonb(OLD) - 'change_seq') THEN
      RETURN NEW;
    END IF;
    IF NOT sensitivity_only_change(to_jsonb(OLD) - 'routing_choice' - 'routing_recorded_by' - 'routing_recorded_at',
                                   to_jsonb(NEW) - 'routing_choice' - 'routing_recorded_by' - 'routing_recorded_at') THEN
      RAISE EXCEPTION 'prescription is signed and cannot be modified'
        USING ERRCODE = 'integrity_constraint_violation';
    END IF;
  END IF;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- One batch for one table in the caller's tenant (RLS scopes it; the function is SECURITY INVOKER). Returns rows numbered; 0 = done.
-- The table name is checked against the nine synced tables, so it can never be an injection vector.
CREATE FUNCTION change_seq_backfill_batch(p_table text, p_limit int) RETURNS int LANGUAGE plpgsql AS $$
DECLARE
  n int;
  prev_skip text := coalesce(current_setting('nabd.skip_updated_at', true), '');
BEGIN
  IF p_table NOT IN ('queue_entries', 'appointments', 'invoices', 'prescriptions', 'vitals', 'waitlist_entries',
                     'procedure_orders', 'administration_orders', 'patients') THEN
    RAISE EXCEPTION 'change_seq_backfill_batch: % is not a synced table', p_table USING ERRCODE = 'invalid_parameter_value';
  END IF;
  IF p_limit IS NULL OR p_limit < 1 OR p_limit > 20000 THEN
    RAISE EXCEPTION 'change_seq_backfill_batch: batch size must be 1..20000' USING ERRCODE = 'invalid_parameter_value';
  END IF;
  PERFORM set_config('nabd.change_seq_backfill', 'on', true);
  PERFORM set_config('nabd.skip_updated_at', 'on', true); -- patients etc. also have a separate set_updated_at trigger (V225 honours this flag)
  EXECUTE format('WITH b AS (SELECT id FROM %1$I WHERE change_seq IS NULL ORDER BY id LIMIT %2$s FOR UPDATE SKIP LOCKED) '
                 'UPDATE %1$I t SET change_seq = t.change_seq FROM b WHERE t.id = b.id', p_table, p_limit);
  GET DIAGNOSTICS n = ROW_COUNT;
  PERFORM set_config('nabd.change_seq_backfill', 'off', true);
  PERFORM set_config('nabd.skip_updated_at', prev_skip, true); -- restore the caller's value, never force it
  RETURN n;
END;
$$;

REVOKE ALL ON FUNCTION change_seq_backfill_batch(text, int) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION change_seq_backfill_batch(text, int) TO nabd_app;
  END IF;
END $$;

-- New rows are always numbered by the trigger, so this CHECK is safe to add unvalidated (no scan); change_seq_finalize() validates it
-- once the backfill is done and then turns it into NOT NULL. migration-lint: the nine tables are not rewritten, ADD CONSTRAINT NOT VALID is metadata-only.
ALTER TABLE queue_entries ADD CONSTRAINT queue_entries_change_seq_nn CHECK (change_seq IS NOT NULL) NOT VALID;
ALTER TABLE appointments ADD CONSTRAINT appointments_change_seq_nn CHECK (change_seq IS NOT NULL) NOT VALID;
ALTER TABLE invoices ADD CONSTRAINT invoices_change_seq_nn CHECK (change_seq IS NOT NULL) NOT VALID;
ALTER TABLE prescriptions ADD CONSTRAINT prescriptions_change_seq_nn CHECK (change_seq IS NOT NULL) NOT VALID;
ALTER TABLE vitals ADD CONSTRAINT vitals_change_seq_nn CHECK (change_seq IS NOT NULL) NOT VALID;
ALTER TABLE waitlist_entries ADD CONSTRAINT waitlist_entries_change_seq_nn CHECK (change_seq IS NOT NULL) NOT VALID;
ALTER TABLE procedure_orders ADD CONSTRAINT procedure_orders_change_seq_nn CHECK (change_seq IS NOT NULL) NOT VALID;
ALTER TABLE administration_orders ADD CONSTRAINT administration_orders_change_seq_nn CHECK (change_seq IS NOT NULL) NOT VALID;
ALTER TABLE patients ADD CONSTRAINT patients_change_seq_nn CHECK (change_seq IS NOT NULL) NOT VALID;

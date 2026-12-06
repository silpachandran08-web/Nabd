SET lock_timeout = '5s';
-- OPS-068: partition indexes carry the parent's index name + the month suffix (plans and the OPS-001 plan pins name them).
-- audit_log_partitions() renames them when it creates a month, but an index added to the parent afterwards (PLT-040
-- idx_audit_log_tenant_patient_ref) cascades onto the months that already exist under a generated name. Rename those.
-- Idempotent: an index already named root || suffix is left alone.
DO $$
DECLARE
  ix record;
BEGIN
  FOR ix IN SELECT c.relname AS leaf, r.relname || substr(p.relname, length('audit_log') + 1) AS want
              FROM pg_inherits m
              JOIN pg_class p ON p.oid = m.inhrelid AND p.relname ~ '^audit_log_y[0-9]{4}m[0-9]{2}$'
              JOIN pg_index i ON i.indrelid = p.oid
              JOIN pg_class c ON c.oid = i.indexrelid
              JOIN pg_inherits h1 ON h1.inhrelid = i.indexrelid
              JOIN pg_inherits h2 ON h2.inhrelid = h1.inhparent
              JOIN pg_class r ON r.oid = h2.inhparent
             WHERE m.inhparent = 'audit_log_months'::regclass
  LOOP
    IF ix.leaf <> ix.want AND to_regclass(ix.want) IS NULL THEN
      EXECUTE format('ALTER INDEX %I RENAME TO %I', ix.leaf, ix.want);
    END IF;
  END LOOP;
END $$;

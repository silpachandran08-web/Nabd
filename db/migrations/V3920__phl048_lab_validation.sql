SET lock_timeout = '5s';
-- PHL-048: pathologist validation and amendments.
--   lab_settings.single_person_validation : a one-person lab may validate its own entries; each such validation is flagged in the audit row
--   lab_results 'amended'                 : an amended result keeps its id and stays the live result of its item (version n+1 is current)
--   lab_result_versions                   : every released version of a result (v1 written at validation, n+1 per amendment), append-only
ALTER TABLE lab_settings ADD COLUMN single_person_validation boolean NOT NULL DEFAULT false;

-- an amended result is still the item's one live result, so a second entry cannot be inserted next to it
DROP INDEX uq_lab_results_live;
-- migration-lint: allow MIG-001 lab_results was created this sprint (V3830) and never applied to production, so the index rebuild is cheap
CREATE UNIQUE INDEX uq_lab_results_live ON lab_results (tenant_id, order_item_id) WHERE status IN ('entered', 'validated', 'released', 'amended');

CREATE TABLE lab_result_versions (
  id             uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  result_id      uuid NOT NULL REFERENCES lab_results (id),
  version        int NOT NULL CHECK (version > 0),
  value_numeric  numeric,
  value_text     text CHECK (char_length(value_text) <= 200),
  flag           text CHECK (flag IN ('N', 'H', 'L', 'HH', 'LL', 'C', 'A')),
  reason         text CHECK (char_length(reason) <= 500),
  changed_by     uuid NOT NULL REFERENCES staff (id),
  changed_at     timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT lab_result_versions_uq UNIQUE (tenant_id, result_id, version)
);
SELECT enforce_tenant_rls('lab_result_versions');

CREATE OR REPLACE FUNCTION lab_result_versions_immutable() RETURNS trigger AS $$
BEGIN
  RAISE EXCEPTION 'lab_result_versions is append-only: % is not permitted', TG_OP;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_lab_result_versions_no_update ON lab_result_versions;
CREATE TRIGGER trg_lab_result_versions_no_update BEFORE UPDATE ON lab_result_versions
  FOR EACH ROW EXECUTE FUNCTION lab_result_versions_immutable();
DROP TRIGGER IF EXISTS trg_lab_result_versions_no_delete ON lab_result_versions;
CREATE TRIGGER trg_lab_result_versions_no_delete BEFORE DELETE ON lab_result_versions
  FOR EACH ROW WHEN (NOT (COALESCE(current_setting('app.tenant_erasure', true), '') <> '' AND nabd_tenant_erasure_caller())) EXECUTE FUNCTION lab_result_versions_immutable();
DROP TRIGGER IF EXISTS trg_lab_result_versions_no_truncate ON lab_result_versions;
CREATE TRIGGER trg_lab_result_versions_no_truncate BEFORE TRUNCATE ON lab_result_versions
  FOR EACH STATEMENT EXECUTE FUNCTION lab_result_versions_immutable();

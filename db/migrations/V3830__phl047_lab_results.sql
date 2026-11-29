SET lock_timeout = '5s';
-- PHL-047: lab results entered by the technician, one live row per order item, and the per-test limits the entry checks read.
-- A result is 'entered' until the pathologist validates it (PHL-048) and is never shown outside the lab before release.
-- Numeric values stay plain numbers so trends and the delta check can query them; RLS and the PHI read audit protect them.
-- flag: N normal, H high, L low, C critical either way (HH/LL are allowed for analysers that send two critical tiers), A abnormal
-- text result; NULL = the test has no reference band for this patient, so nothing was flagged.
-- range_version: the lab_reference_ranges version the flag was computed against (0 = the test had none).
-- calculated and comment are beyond the spec's column list: the grid labels calculated results, and a value beyond the analyser's
-- measurable range needs a comment ('>500, diluted').
-- Test limits are clinical content the lab enters (lab:catalogue); none is seeded. calculation names a built-in formula whose
-- inputs are found among the order's tests by LOINC (see LabCalculations).
ALTER TABLE lab_tests
  ADD COLUMN delta_limit_abs   numeric CHECK (delta_limit_abs > 0),
  ADD COLUMN delta_limit_pct   numeric CHECK (delta_limit_pct > 0),
  ADD COLUMN delta_window_days int CHECK (delta_window_days BETWEEN 1 AND 3650),
  ADD COLUMN measurable_low    numeric,
  ADD COLUMN measurable_high   numeric,
  ADD COLUMN calculation       text CHECK (calculation IN ('LDL_FRIEDEWALD', 'EGFR_CKD_EPI', 'AG_RATIO')),
  ADD CONSTRAINT lab_tests_measurable_order CHECK (measurable_low IS NULL OR measurable_high IS NULL OR measurable_low < measurable_high) NOT VALID;

CREATE TABLE lab_results (
  id            uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id     uuid NOT NULL REFERENCES tenants (id),
  order_item_id uuid NOT NULL REFERENCES lab_order_items (id),
  sample_id     uuid NOT NULL REFERENCES lab_samples (id),
  test_id       uuid NOT NULL REFERENCES lab_tests (id),
  patient_id    uuid NOT NULL REFERENCES patients (id),
  value_numeric numeric,
  value_text    text CHECK (length(value_text) <= 200),
  unit          text CHECK (length(unit) <= 40),
  comment       text CHECK (length(comment) <= 500),
  flag          text CHECK (flag IN ('N', 'H', 'L', 'HH', 'LL', 'C', 'A')),
  delta_flag    boolean NOT NULL DEFAULT false,
  range_version int NOT NULL DEFAULT 0 CHECK (range_version >= 0),
  calculated    boolean NOT NULL DEFAULT false,
  source        text NOT NULL DEFAULT 'manual' CHECK (source IN ('manual', 'analyser', 'partner')),
  status        text NOT NULL DEFAULT 'entered' CHECK (status IN ('entered', 'validated', 'released', 'amended', 'cancelled')),
  version       int NOT NULL DEFAULT 1 CHECK (version > 0),
  entered_by    uuid REFERENCES staff (id),
  entered_at    timestamptz NOT NULL DEFAULT now(),
  validated_by  uuid REFERENCES staff (id),
  validated_at  timestamptz,
  released_at   timestamptz,
  CHECK (value_numeric IS NOT NULL OR value_text IS NOT NULL)
);
-- one live result per order item; amended and cancelled rows (PHL-048) are history and do not count
CREATE UNIQUE INDEX uq_lab_results_live ON lab_results (tenant_id, order_item_id) WHERE status IN ('entered', 'validated', 'released');
CREATE INDEX idx_lab_results_history ON lab_results (tenant_id, patient_id, test_id, released_at DESC);
CREATE INDEX idx_lab_results_sample ON lab_results (tenant_id, sample_id);
SELECT enforce_tenant_rls('lab_results');

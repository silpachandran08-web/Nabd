SET lock_timeout = '5s';
-- PHL-054: daily QC. A lot of control material has a target mean and SD per analyte (test) and level; a run records one value per
-- test and level, the Westgard multirule (LabWestgard) evaluates it and a 'reject' violation blocks validation of that analyte
-- (LabQcGate) until a corrective action is recorded and a later run passes (resolved_at is then set). History is never deleted.
-- analyser_id has no foreign key: the repo has no analyser register yet; it is a free reference (null = by hand, no analyser).

CREATE TABLE lab_qc_lots (
  id         uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id  uuid NOT NULL REFERENCES tenants (id),
  material   text NOT NULL CHECK (length(material) BETWEEN 1 AND 120),
  lot_no     text NOT NULL CHECK (length(lot_no) BETWEEN 1 AND 60),
  expiry     date,
  created_by uuid REFERENCES staff (id),
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_lab_qc_lots_lot ON lab_qc_lots (tenant_id, material, lot_no);
SELECT enforce_tenant_rls('lab_qc_lots');

-- the target mean and SD the lab enters (from the material insert or its own establishment); no value is seeded
CREATE TABLE lab_qc_targets (
  lot_id    uuid NOT NULL REFERENCES lab_qc_lots (id),
  tenant_id uuid NOT NULL REFERENCES tenants (id),
  test_id   uuid NOT NULL REFERENCES lab_tests (id),
  level     int NOT NULL CHECK (level BETWEEN 1 AND 3),
  mean      numeric NOT NULL,
  sd        numeric NOT NULL CHECK (sd > 0),
  PRIMARY KEY (lot_id, test_id, level)
);
SELECT enforce_tenant_rls('lab_qc_targets');

CREATE TABLE lab_qc_runs (
  id          uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id   uuid NOT NULL REFERENCES tenants (id),
  analyser_id uuid,
  lot_id      uuid NOT NULL REFERENCES lab_qc_lots (id),
  run_at      timestamptz NOT NULL DEFAULT now(),
  entered_by  uuid REFERENCES staff (id),
  source      text NOT NULL DEFAULT 'manual' CHECK (source IN ('manual', 'analyser'))
);
CREATE INDEX idx_lab_qc_runs_lot ON lab_qc_runs (tenant_id, lot_id, run_at);
SELECT enforce_tenant_rls('lab_qc_runs');

CREATE TABLE lab_qc_results (
  id        uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id uuid NOT NULL REFERENCES tenants (id),
  run_id    uuid NOT NULL REFERENCES lab_qc_runs (id),
  test_id   uuid NOT NULL REFERENCES lab_tests (id),
  level     int NOT NULL CHECK (level BETWEEN 1 AND 3),
  value     numeric NOT NULL,
  z         numeric NOT NULL,
  UNIQUE (run_id, test_id, level)
);
CREATE INDEX idx_lab_qc_results_test ON lab_qc_results (tenant_id, test_id, run_id);
SELECT enforce_tenant_rls('lab_qc_results');

-- one row per test of a run that broke a rule: 'warn' (1-2s) only informs, 'reject' blocks until resolved
CREATE TABLE lab_qc_violations (
  id                uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id         uuid NOT NULL REFERENCES tenants (id),
  run_id            uuid NOT NULL REFERENCES lab_qc_runs (id),
  test_id           uuid NOT NULL REFERENCES lab_tests (id),
  analyser_id       uuid,
  rule              text NOT NULL CHECK (rule IN ('1-2s', '1-3s', '2-2s', 'R-4s', '4-1s', '10x')),
  status            text NOT NULL CHECK (status IN ('warn', 'reject')),
  corrective_action text CHECK (length(corrective_action) <= 120),
  corrective_note   text CHECK (length(corrective_note) <= 1000),
  corrected_by      uuid REFERENCES staff (id),
  corrected_at      timestamptz,
  resolved_at       timestamptz,
  resolved_by_run   uuid REFERENCES lab_qc_runs (id),
  created_at        timestamptz NOT NULL DEFAULT now(),
  UNIQUE (run_id, test_id, rule)
);
CREATE INDEX idx_lab_qc_violations_open ON lab_qc_violations (tenant_id, test_id) WHERE status = 'reject' AND resolved_at IS NULL;
SELECT enforce_tenant_rls('lab_qc_violations');

SET lock_timeout = '5s';
-- CLN-053: the growth-watch list (a child joins when a faltering rule fires; at most one open row per child) and the milestone checklist
-- a doctor records at a visit (one record per visit and age band; items carry achieved / not_yet / concern per code).
CREATE TABLE growth_watch (
  tenant_id  uuid NOT NULL REFERENCES tenants (id),
  patient_id uuid NOT NULL,
  reason     text NOT NULL CHECK (reason IN ('z_below_minus_2', 'percentile_drop_2_lines')),
  indicator  text NOT NULL CHECK (indicator IN ('wfa', 'lhfa', 'wfl')),
  added_at   timestamptz NOT NULL DEFAULT now(),
  cleared_at timestamptz,
  PRIMARY KEY (tenant_id, patient_id, added_at),
  CONSTRAINT growth_watch_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE UNIQUE INDEX growth_watch_one_open ON growth_watch (tenant_id, patient_id) WHERE cleared_at IS NULL;
SELECT enforce_tenant_rls('growth_watch');

CREATE TABLE milestone_records (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id       uuid NOT NULL REFERENCES tenants (id),
  patient_id      uuid NOT NULL,
  queue_entry_id  uuid NOT NULL,
  content_version int  NOT NULL,
  age_band        text NOT NULL,
  items           jsonb NOT NULL CHECK (jsonb_typeof(items) = 'array'),
  recorded_by     uuid NOT NULL REFERENCES staff (id),
  recorded_at     timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, queue_entry_id, age_band),
  CONSTRAINT milestone_records_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE INDEX idx_milestone_records_patient ON milestone_records (tenant_id, patient_id, recorded_at DESC);
SELECT enforce_tenant_rls('milestone_records');

SET lock_timeout = '5s';
-- CLN-015: the doctor's results inbox. One row per (result, doctor): a released lab result for the ordering doctor, or an outside
-- report filed at the desk for the patient's last treating doctor. The row is the doctor's to-do and the record of who reviewed it.
-- flag/ack_due_at come from the lab module (the escalation clock stays owned by PHL-050: the inbox only shows it and its acknowledge
-- closes it). test_name/value_text are a copy of what the lab released, kept so the inbox lists without calling the lab per row.
CREATE TABLE result_reviews (
  id                uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id         uuid NOT NULL REFERENCES tenants (id),
  patient_id        uuid NOT NULL,
  source_kind       text NOT NULL CHECK (source_kind IN ('lab', 'upload')),
  source_id         uuid NOT NULL, -- lab_results.id, or visit_attachments.id for an outside report
  doctor_id         uuid NOT NULL,
  flag              text NOT NULL CHECK (flag IN ('normal', 'abnormal', 'critical')),
  test_name         text NOT NULL CHECK (length(test_name) <= 200),
  value_text        text CHECK (length(value_text) <= 200),
  released_at       timestamptz NOT NULL,
  ack_due_at        timestamptz,
  status            text NOT NULL DEFAULT 'new' CHECK (status IN ('new', 'reviewed', 'critical_acknowledged')),
  reviewed_by       uuid,
  reviewed_at       timestamptz,
  licence_no        text,
  read_back         text CHECK (length(read_back) <= 500),
  add_to_next_visit boolean NOT NULL DEFAULT false,
  messaged_at       timestamptz,
  created_at        timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT fk_result_reviews_patient FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT fk_result_reviews_doctor FOREIGN KEY (tenant_id, doctor_id) REFERENCES staff (tenant_id, id),
  CONSTRAINT ck_result_reviews_reviewed CHECK (status = 'new' OR (reviewed_by IS NOT NULL AND reviewed_at IS NOT NULL)),
  CONSTRAINT ck_result_reviews_readback CHECK (status <> 'critical_acknowledged' OR length(btrim(read_back)) > 0)
);
-- the consumer is at-least-once: the same result for the same doctor is one row
CREATE UNIQUE INDEX uq_result_reviews_source ON result_reviews (tenant_id, source_kind, source_id, doctor_id);
CREATE INDEX idx_result_reviews_doctor ON result_reviews (tenant_id, doctor_id, status, released_at DESC);
CREATE INDEX idx_result_reviews_patient ON result_reviews (tenant_id, patient_id, reviewed_at) WHERE add_to_next_visit;
SELECT enforce_tenant_rls('result_reviews');

SET lock_timeout = '5s';
-- PHL-049: a validated lab order becomes one report (a PDF) per version. The ordering doctor sees it in the results inbox;
-- the patient gets a secure-link message when the policy lets it out (auto-release, the doctor's release or the N-hour timer).

-- N hours the report waits for the doctor before it goes to the patient on its own; null = no timer
ALTER TABLE lab_settings ADD COLUMN auto_release_hours int CHECK (auto_release_hours BETWEEN 1 AND 168);

CREATE TABLE lab_reports (
  id              uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id       uuid NOT NULL REFERENCES tenants (id),
  order_id        uuid NOT NULL REFERENCES lab_orders (id),
  patient_id      uuid NOT NULL REFERENCES patients (id),
  version         int NOT NULL CHECK (version > 0),
  status          text NOT NULL CHECK (status IN ('withheld', 'released', 'superseded')),
  sensitive       boolean NOT NULL DEFAULT false,
  critical        boolean NOT NULL DEFAULT false,
  file_id         uuid NOT NULL REFERENCES file_objects (id),
  pdf_sha256      text NOT NULL,
  verify_code     text NOT NULL UNIQUE,
  due_at          timestamptz,
  release_mode    text CHECK (release_mode IN ('auto', 'doctor', 'lab', 'timer', 'amended')),
  released_at     timestamptz,
  released_by     uuid REFERENCES staff (id),
  link_id         uuid,
  patient_notice  text CHECK (patient_notice IN ('sent', 'blocked', 'failed')),
  notice_error    text CHECK (length(notice_error) <= 300),
  created_by      uuid NOT NULL REFERENCES staff (id),
  created_at      timestamptz NOT NULL DEFAULT now(),
  acknowledged_by uuid REFERENCES staff (id),
  acknowledged_at timestamptz,
  superseded_at   timestamptz,
  UNIQUE (tenant_id, order_id, version),
  CHECK (status <> 'released' OR released_at IS NOT NULL)
);
CREATE INDEX idx_lab_reports_recent ON lab_reports (tenant_id, created_at DESC);
CREATE INDEX idx_lab_reports_due ON lab_reports (tenant_id, due_at) WHERE status = 'withheld' AND due_at IS NOT NULL;
SELECT enforce_tenant_rls('lab_reports');

-- the generated report PDF is a server-made file like the prescription's
ALTER TABLE file_objects DROP CONSTRAINT file_objects_purpose_check;
ALTER TABLE file_objects ADD CONSTRAINT file_objects_purpose_check
  CHECK (purpose IN ('outside_report', 'clinical_photo', 'xray', 'consent_form', 'claim_pack', 'signature', 'prescription', 'paper_rx', 'estimate', 'lab_report')) NOT VALID; -- keeps V4000's FIN-030 'estimate'
ALTER TABLE file_objects VALIDATE CONSTRAINT file_objects_purpose_check;

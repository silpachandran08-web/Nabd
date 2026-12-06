SET lock_timeout = '5s';
-- CLN-049 (FRD DERM-04/06/07): patch tests with 48 h / 72 h readings, body-map marks per visit, photo follow-ups with a single-use
-- patient upload link. Nothing clinical is seeded: the patch-test series and allergen codes are typed by the clinic, grades are the
-- ICDRG symbols the spec names, morphology is a short clinic-chosen label (no vocabulary is shipped).
CREATE TABLE patch_tests (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id        uuid NOT NULL REFERENCES tenants (id),
  patient_id       uuid NOT NULL,
  queue_entry_id   uuid NOT NULL REFERENCES queue_entries (id),
  series_code      text NOT NULL CHECK (series_code ~ '^[A-Za-z0-9_.-]{1,40}$'),
  allergens        jsonb NOT NULL CHECK (jsonb_typeof(allergens) = 'array' AND jsonb_array_length(allergens) BETWEEN 1 AND 100),
  applied_at       timestamptz NOT NULL,
  -- {"48": {"recordedAt": "...", "recordedBy": "...", "grades": {"1": "++"}}, "72": {...}}
  readings         jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(readings) = 'object'),
  -- {"48": "<appointment id>", "72": "<appointment id>"}: the reading requests (appointments in status requested)
  reading_requests jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(reading_requests) = 'object'),
  status           text NOT NULL DEFAULT 'applied' CHECK (status IN ('applied', 'complete')),
  created_by       uuid NOT NULL REFERENCES staff (id),
  created_at       timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT patch_tests_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE INDEX idx_patch_tests_patient ON patch_tests (tenant_id, patient_id, applied_at DESC);
CREATE INDEX idx_patch_tests_open ON patch_tests (tenant_id, created_by) WHERE status = 'applied';
SELECT enforce_tenant_rls('patch_tests');

CREATE TABLE body_map_marks (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  patient_id     uuid NOT NULL,
  queue_entry_id uuid NOT NULL REFERENCES queue_entries (id),
  n              int  NOT NULL CHECK (n BETWEEN 1 AND 99),
  view           text NOT NULL CHECK (view IN ('front', 'back')),
  x              numeric(5, 4) NOT NULL CHECK (x BETWEEN 0 AND 1),
  y              numeric(5, 4) NOT NULL CHECK (y BETWEEN 0 AND 1),
  morphology     text NOT NULL CHECK (length(btrim(morphology)) BETWEEN 1 AND 60),
  note           text CHECK (length(note) <= 500),
  recorded_by    uuid NOT NULL REFERENCES staff (id),
  recorded_at    timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT body_map_marks_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT uq_body_map_marks_visit_n UNIQUE (tenant_id, queue_entry_id, n)
);
CREATE INDEX idx_body_map_marks_patient ON body_map_marks (tenant_id, patient_id, queue_entry_id);
SELECT enforce_tenant_rls('body_map_marks');

CREATE TABLE photo_followups (
  id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id         uuid NOT NULL REFERENCES tenants (id),
  patient_id        uuid NOT NULL,
  interval_days     int  NOT NULL CHECK (interval_days BETWEEN 1 AND 365),
  mode              text NOT NULL CHECK (mode IN ('visit', 'send_photo')),
  next_due_on       date NOT NULL,
  -- active: waiting for the due date; due: the reminder went out, nothing received yet; closed: not used by this story
  status            text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'due', 'closed')),
  reminded_at       timestamptz,
  reminder_attempts int  NOT NULL DEFAULT 0,
  last_received_on  date,
  created_by        uuid NOT NULL REFERENCES staff (id),
  created_at        timestamptz NOT NULL DEFAULT now(),
  updated_at        timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT photo_followups_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
-- one open follow-up per patient: a new one with another interval replaces the interval of the open one
CREATE UNIQUE INDEX uq_photo_followups_open ON photo_followups (tenant_id, patient_id) WHERE status IN ('active', 'due');
CREATE INDEX idx_photo_followups_due ON photo_followups (tenant_id, next_due_on) WHERE status IN ('active', 'due');
SELECT enforce_tenant_rls('photo_followups');

-- The patient's secure upload link: only the SHA-256 of the token is stored; one use, 48 hours, bound to one follow-up.
CREATE TABLE photo_upload_links (
  id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id   uuid NOT NULL REFERENCES tenants (id),
  followup_id uuid NOT NULL REFERENCES photo_followups (id),
  token_hash  text NOT NULL UNIQUE,
  expires_at  timestamptz NOT NULL,
  used_at     timestamptz,
  created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_photo_upload_links_followup ON photo_upload_links (tenant_id, followup_id);
SELECT enforce_tenant_rls('photo_upload_links');

-- Photos the patient sent themselves: no visit, no staff member. Timeline label 'patient-submitted'.
ALTER TABLE clinical_photos ADD COLUMN IF NOT EXISTS source text NOT NULL DEFAULT 'staff';
ALTER TABLE clinical_photos ADD CONSTRAINT clinical_photos_source_check CHECK (source IN ('staff', 'patient_submitted')) NOT VALID;
ALTER TABLE clinical_photos ALTER COLUMN queue_entry_id DROP NOT NULL;
ALTER TABLE clinical_photos ALTER COLUMN created_by DROP NOT NULL;
ALTER TABLE clinical_photos ADD CONSTRAINT clinical_photos_staff_source_check
  CHECK (source = 'patient_submitted' OR (queue_entry_id IS NOT NULL AND created_by IS NOT NULL)) NOT VALID;

-- A patch-test reading request is a held booking (appointments.status = 'requested') with its own review reason.
ALTER TABLE booking_request_details DROP CONSTRAINT IF EXISTS booking_request_details_review_reason_check;
ALTER TABLE booking_request_details ADD CONSTRAINT booking_request_details_review_reason_check
  CHECK (review_reason IN ('new_patient','over_cap','triage_flag','procedure','group','policy_review','patch_test_reading')) NOT VALID;
SELECT nabd_adopt_definer_functions();

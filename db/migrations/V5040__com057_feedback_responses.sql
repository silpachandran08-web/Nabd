SET lock_timeout = '5s';
-- COM-057: one-tap post-visit feedback (0-10) from the chat. One answer per visit (unique per clinic and encounter, so a repeat is a
-- 409 ALREADY_ANSWERED). The category is tapped by the patient, never inferred. The comment is stored encrypted (FieldCipher, AAD bound
-- to the row) and is never read by the review-request logic: nothing here decides who gets the review link (COM-056).
-- wants_callback / complaint_ref: the "call me" answer on a 0-6 score; the complaint itself waits on COM-058 (DECISIONS_PENDING).
CREATE TABLE feedback_responses (
  id             uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  encounter_id   uuid NOT NULL,
  patient_id     uuid NOT NULL,
  doctor_id      uuid,
  score          smallint NOT NULL CHECK (score BETWEEN 0 AND 10),
  category       text CHECK (category IS NULL OR category IN ('waiting_time','billing','staff_behaviour','cleanliness','doctor_communication','privacy')),
  comment_enc    bytea,
  wants_callback boolean NOT NULL DEFAULT false,
  complaint_ref  text,
  channel        text NOT NULL DEFAULT 'whatsapp',
  created_at     timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT feedback_responses_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE UNIQUE INDEX uq_feedback_responses_encounter ON feedback_responses (tenant_id, encounter_id);
CREATE INDEX idx_feedback_responses_doctor_day ON feedback_responses (tenant_id, doctor_id, created_at);
SELECT enforce_tenant_rls('feedback_responses');
SELECT nabd_adopt_definer_functions();

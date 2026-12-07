SET lock_timeout = '5s';
-- COM-047: what a patient filled in on the optional pre-visit WhatsApp Flow (reason, allergies, medicines, card photo). It is
-- PATIENT-REPORTED and unreviewed: answers_enc holds the sealed JSON (FieldCipher, bound to the row); nothing here is written to the
-- allergy register until a clinician confirms an entry (reviewed_* record that a clinician looked). media_refs are Comms media ids
-- (already scanned there). One submission per appointment: a second submit is refused, never merged.
CREATE TABLE visit_intake_submissions (
  id             uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  appointment_id uuid NOT NULL REFERENCES appointments(id),
  patient_id     uuid NOT NULL REFERENCES patients(id),
  answers_enc    bytea NOT NULL,
  media_refs     uuid[] NOT NULL DEFAULT '{}',
  submitted_at   timestamptz NOT NULL DEFAULT now(),
  reviewed_by    uuid REFERENCES staff(id),
  reviewed_at    timestamptz
);
ALTER TABLE visit_intake_submissions ADD CONSTRAINT visit_intake_media_max CHECK (cardinality(media_refs) <= 3) NOT VALID;
CREATE UNIQUE INDEX uq_visit_intake_appointment ON visit_intake_submissions (tenant_id, appointment_id);
CREATE INDEX idx_visit_intake_patient ON visit_intake_submissions (tenant_id, patient_id, submitted_at DESC);
SELECT enforce_tenant_rls('visit_intake_submissions');
SELECT nabd_adopt_definer_functions();

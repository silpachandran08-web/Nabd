SET lock_timeout = '5s';
-- COM-033: a voice note or photo the patient sent on WhatsApp is attached to a visit by reception and shown in the consult
-- through the existing visit-attachment list. Expand only: a new file purpose, a new attachment kind, and the time the patient sent it.
-- (visit_attachments and file_objects are small per tenant; VALIDATE runs in the same migration, before traffic.)
ALTER TABLE file_objects DROP CONSTRAINT file_objects_purpose_check;
ALTER TABLE file_objects ADD CONSTRAINT file_objects_purpose_check
  CHECK (purpose IN ('outside_report', 'clinical_photo', 'xray', 'consent_form', 'claim_pack', 'signature', 'prescription', 'paper_rx', 'estimate', 'lab_report', 'whatsapp_media')) NOT VALID;
ALTER TABLE file_objects VALIDATE CONSTRAINT file_objects_purpose_check;

ALTER TABLE visit_attachments DROP CONSTRAINT visit_attachments_kind_check;
ALTER TABLE visit_attachments ADD CONSTRAINT visit_attachments_kind_check
  CHECK (kind IN ('outside_report', 'photo', 'xray', 'patient_media')) NOT VALID;
ALTER TABLE visit_attachments VALIDATE CONSTRAINT visit_attachments_kind_check;
ALTER TABLE visit_attachments ADD COLUMN received_at timestamptz;

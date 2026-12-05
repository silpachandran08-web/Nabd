SET lock_timeout = '5s';
-- CLN-054: images and short videos attached to a visit, shown beside the note (ENT endoscopy; shared with ORTH/GYN). The bytes live in
-- the PLT-029 pipeline (file_objects: type check, antivirus, metadata strip); a row only points at the upload. poster_object_key is
-- filled by the video transcode worker (not built yet), so it stays null for now. Rows are clinical records: never deleted here.
CREATE TABLE visit_media (
  id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id         uuid NOT NULL REFERENCES tenants(id),
  patient_id        uuid NOT NULL,
  queue_entry_id    uuid NOT NULL REFERENCES queue_entries(id),
  upload_id         uuid NOT NULL REFERENCES file_objects(id),
  kind              text NOT NULL CHECK (kind IN ('endoscopy_image', 'endoscopy_video', 'xray', 'ultrasound', 'other')),
  note              text CHECK (length(note) <= 500),
  poster_object_key text,
  reviewed_by       uuid REFERENCES staff(id),
  reviewed_at       timestamptz,
  created_by        uuid NOT NULL REFERENCES staff(id),
  created_at        timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT visit_media_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT uq_visit_media_upload UNIQUE (tenant_id, upload_id),
  CONSTRAINT visit_media_reviewed CHECK ((reviewed_by IS NULL) = (reviewed_at IS NULL))
);
CREATE INDEX idx_visit_media_visit ON visit_media (tenant_id, queue_entry_id, created_at);
CREATE INDEX idx_visit_media_review ON visit_media (tenant_id, kind, reviewed_at);
SELECT enforce_tenant_rls('visit_media');

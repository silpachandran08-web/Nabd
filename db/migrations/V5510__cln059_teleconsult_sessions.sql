SET lock_timeout = '5s';
-- CLN-059: one row per teleconsult visit (queue entry): the pre-call checks (identity, consent, recording consent, modality), the partner room,
-- the patient's secure link (only its SHA-256 is kept, so a database read cannot open the room) and the start/end of the call.
-- Owned by clinical. The partner room reference is an opaque id; no name, phone or clinical text is stored here.
CREATE TABLE teleconsult_sessions (
  id                   uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id            uuid NOT NULL REFERENCES tenants(id),
  patient_id           uuid NOT NULL,
  queue_entry_id       uuid NOT NULL REFERENCES queue_entries(id),
  doctor_id            uuid NOT NULL,
  booking_ref          uuid,
  starts_at            timestamptz,
  partner              text,
  room_ref             text,
  first_consult        boolean NOT NULL DEFAULT false,
  identity_method      text,
  id_type              text,
  consent_kind         text,
  recording_consent    boolean NOT NULL DEFAULT false,
  modality             text,
  checks_at            timestamptz,
  checks_by            uuid,
  link_hash            bytea,
  link_expires_at      timestamptz,
  device_check_at      timestamptz,
  started_at           timestamptz,
  ended_at             timestamptz,
  duration_seconds     integer,
  recording_object_key text,
  created_at           timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE UNIQUE INDEX uq_teleconsult_sessions_entry ON teleconsult_sessions (tenant_id, queue_entry_id);
CREATE UNIQUE INDEX uq_teleconsult_sessions_link ON teleconsult_sessions (link_hash) WHERE link_hash IS NOT NULL;
ALTER TABLE teleconsult_sessions ADD CONSTRAINT teleconsult_sessions_consent_ck CHECK (consent_kind IN ('implied_patient_initiated', 'explicit')) NOT VALID;
ALTER TABLE teleconsult_sessions ADD CONSTRAINT teleconsult_sessions_modality_ck CHECK (modality IN ('video', 'audio', 'text')) NOT VALID;
ALTER TABLE teleconsult_sessions ADD CONSTRAINT teleconsult_sessions_identity_ck CHECK (identity_method IN ('known_patient', 'photo_id', 'verbal_demographics')) NOT VALID;
SELECT enforce_tenant_rls('teleconsult_sessions');
SELECT nabd_adopt_definer_functions();

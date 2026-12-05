SET lock_timeout = '5s';
-- COM-046: the day-after "How are you feeling?" check-in. One row per completed visit that was scheduled for a check-in
-- (unique per encounter, so a redelivered visit.completed finds it). response/routed_to hold the patient's button press and where
-- it went; no free text, no diagnosis. engagement_checkin_settings is the clinic's switch (no row = on) and the visit types it
-- opted out of ('vaccination', 'consultation').
CREATE TABLE engagement_checkins (
  id            uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id     uuid NOT NULL REFERENCES tenants(id),
  encounter_id  uuid NOT NULL,
  patient_id    uuid NOT NULL,
  doctor_id     uuid,
  request_id    uuid,
  send_at       timestamptz NOT NULL,
  response      text NOT NULL DEFAULT 'none' CHECK (response IN ('good', 'not_well', 'talk', 'none')),
  responded_at  timestamptz,
  routed_to     text CHECK (routed_to IN ('nurse_inbox', 'desk_callback', 'reception_thread')),
  created_at    timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT engagement_checkins_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE UNIQUE INDEX uq_engagement_checkins_encounter ON engagement_checkins (tenant_id, encounter_id);
CREATE INDEX idx_engagement_checkins_patient_open ON engagement_checkins (tenant_id, patient_id, send_at) WHERE response = 'none';
SELECT enforce_tenant_rls('engagement_checkins');

CREATE TABLE engagement_checkin_settings (
  tenant_id            uuid PRIMARY KEY REFERENCES tenants(id),
  enabled              boolean NOT NULL DEFAULT true,
  disabled_visit_types text[] NOT NULL DEFAULT '{}' CHECK (disabled_visit_types <@ ARRAY['vaccination', 'consultation']::text[]),
  updated_by           uuid REFERENCES staff(id),
  updated_at           timestamptz NOT NULL DEFAULT now()
);
SELECT enforce_tenant_rls('engagement_checkin_settings');
SELECT nabd_adopt_definer_functions();

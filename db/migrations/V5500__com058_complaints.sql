SET lock_timeout = '5s';
-- COM-058: the clinic's complaints and grievance queue. One row per complaint with an owner (assigned_staff_id), the deadline of its
-- current level (sla_due_at) and the level L1 front desk -> L2 -> L3 (a 'privacy' complaint starts at L3). description_enc holds the
-- patient's words sealed with FieldCipher (bound to the row); events and notifications never carry them.
-- statutory_due_at: the market's statutory limit for a privacy complaint, from regions.grievance_resolve_days (NULL = "without undue delay").
CREATE TABLE complaints (
  id                uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id         uuid NOT NULL REFERENCES tenants(id),
  public_ref        text NOT NULL,
  patient_id        uuid REFERENCES patients(id),
  encounter_id      uuid,
  category          text NOT NULL CHECK (category IN ('waiting_time', 'billing', 'staff_behaviour', 'cleanliness', 'doctor_communication', 'privacy', 'service', 'other')),
  channel           text NOT NULL CHECK (channel IN ('whatsapp', 'desk', 'email', 'phone')),
  description_enc   bytea,
  level             smallint NOT NULL CHECK (level BETWEEN 1 AND 3),
  status            text NOT NULL CHECK (status IN ('new', 'in_progress', 'escalated', 'resolved', 'closed')),
  assigned_staff_id uuid REFERENCES staff(id),
  sla_due_at        timestamptz NOT NULL,
  statutory_due_at  timestamptz,
  acknowledged_at   timestamptz,
  resolved_at       timestamptz,
  privacy           boolean NOT NULL DEFAULT false,
  created_at        timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_complaints_ref ON complaints (tenant_id, public_ref);
CREATE INDEX idx_complaints_open_due ON complaints (tenant_id, sla_due_at) WHERE status IN ('new', 'in_progress', 'escalated');
CREATE INDEX idx_complaints_list ON complaints (tenant_id, created_at DESC, id DESC);
CREATE INDEX idx_complaints_patient ON complaints (tenant_id, patient_id) WHERE patient_id IS NOT NULL;
SELECT enforce_tenant_rls('complaints');

-- Every step of a complaint, append-only (a row is never changed): the timeline shows actor and time.
CREATE TABLE complaint_events (
  id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  complaint_id uuid NOT NULL REFERENCES complaints(id),
  kind         text NOT NULL,
  actor_ref    text NOT NULL,
  note_enc     bytea,
  at           timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_complaint_events_complaint ON complaint_events (tenant_id, complaint_id, id);
SELECT enforce_tenant_rls('complaint_events');
CREATE FUNCTION complaint_events_no_update() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'complaint_events is append-only: UPDATE is not permitted' USING ERRCODE = 'integrity_constraint_violation';
END $$;
CREATE TRIGGER trg_complaint_events_no_update BEFORE UPDATE ON complaint_events
  FOR EACH ROW EXECUTE FUNCTION complaint_events_no_update();

-- Market data for the two cards of ADM-033 (no region switch in code): the statutory days to resolve a privacy complaint, and the date a
-- market's e-invoicing phase-2 onboarding is due. Both stay NULL until the DPO / finance owner of the market sets them.
ALTER TABLE regions ADD COLUMN grievance_resolve_days int;
ALTER TABLE regions ADD CONSTRAINT regions_grievance_days_pos CHECK (grievance_resolve_days IS NULL OR grievance_resolve_days > 0) NOT VALID;
ALTER TABLE regions ADD COLUMN einvoice_onboarding_due date;
-- India DPDP grievance: resolve within 90 days (COM-058 spec). NEEDS LEGAL CHECK. KSA PDPL says "without undue delay": no number, stays NULL.
UPDATE regions SET grievance_resolve_days = 90 WHERE code = 'IN';
SELECT nabd_adopt_definer_functions();

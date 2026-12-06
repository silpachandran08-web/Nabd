SET lock_timeout = '5s';
-- CLN-054: one audiogram per visit, stored as a grid of thresholds (ear x conduction x frequency, dB HL, masking flag). The service
-- validates every cell (-10..120 dB HL, standard frequencies, no duplicate cell) before the row is written; a repeat save replaces
-- the grid. The chart is drawn by the client from this grid.
CREATE TABLE audiograms (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  patient_id     uuid NOT NULL,
  queue_entry_id uuid NOT NULL REFERENCES queue_entries(id),
  thresholds     jsonb NOT NULL CHECK (jsonb_typeof(thresholds) = 'array'),
  recorded_by    uuid NOT NULL REFERENCES staff(id),
  recorded_at    timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT audiograms_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT uq_audiograms_visit UNIQUE (tenant_id, queue_entry_id)
);
SELECT enforce_tenant_rls('audiograms');

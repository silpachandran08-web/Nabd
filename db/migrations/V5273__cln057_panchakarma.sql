SET lock_timeout = '5s';
-- CLN-057 (AYU-02): a panchakarma block of 7, 14 or 21 days with one row per day (attendance and therapist note). A block may be
-- linked to a package the patient bought (package_instance_item_id; checked through packages.api, no FK across modules).
-- next_reminder_on is the day the patient's next-day reminder is due ("scheduled"); the send itself waits for an approved template.
CREATE TABLE panchakarma_blocks (
  id                       uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id                uuid NOT NULL REFERENCES tenants (id),
  patient_id               uuid NOT NULL,
  queue_entry_id           uuid REFERENCES queue_entries (id),
  package_instance_item_id uuid,
  name                     text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 120),
  total_days               int  NOT NULL CHECK (total_days IN (7, 14, 21)),
  start_date               date NOT NULL,
  status                   text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'completed', 'cancelled')),
  next_reminder_on         date,
  created_by               uuid NOT NULL,
  created_at               timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT fk_panchakarma_blocks_patient FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT uq_panchakarma_blocks_tenant_id UNIQUE (tenant_id, id)
);
CREATE INDEX idx_panchakarma_blocks_patient ON panchakarma_blocks (tenant_id, patient_id, start_date DESC);
SELECT enforce_tenant_rls('panchakarma_blocks');

CREATE TABLE panchakarma_days (
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  block_id       uuid NOT NULL,
  day_no         int  NOT NULL CHECK (day_no BETWEEN 1 AND 21),
  attended       boolean NOT NULL DEFAULT false,
  therapist_note text CHECK (therapist_note IS NULL OR length(therapist_note) <= 2000),
  marked_by      uuid,
  marked_at      timestamptz,
  PRIMARY KEY (tenant_id, block_id, day_no),
  CONSTRAINT fk_panchakarma_days_block FOREIGN KEY (tenant_id, block_id) REFERENCES panchakarma_blocks (tenant_id, id) ON DELETE CASCADE
);
SELECT enforce_tenant_rls('panchakarma_days');

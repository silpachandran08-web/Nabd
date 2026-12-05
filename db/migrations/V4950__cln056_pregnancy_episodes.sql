SET lock_timeout = '5s';
-- CLN-056 (GYN-01/02): a pregnancy episode (LMP, cycle length, EDD by LMP and by dating scan, the chosen working EDD, gravida/para, risk flags)
-- and its generated ANC schedule items. Clinical records: never deleted here; an episode is closed with an outcome. At most one active
-- episode per patient. The patient_pregnancy_status row (the Rx safety rules' input) is written by the clinical module, never from here.
CREATE TABLE IF NOT EXISTS pregnancy_episodes (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  patient_id   uuid NOT NULL,
  lmp          date NOT NULL,
  cycle_days   integer NOT NULL DEFAULT 28 CHECK (cycle_days BETWEEN 21 AND 45),
  edd_lmp      date NOT NULL,
  edd_scan     date,
  working_edd  date NOT NULL,
  edd_source   text NOT NULL CHECK (edd_source IN ('lmp', 'scan')),
  gravida      integer CHECK (gravida BETWEEN 1 AND 30),
  para         integer CHECK (para BETWEEN 0 AND 30),
  risk_flags   text[] NOT NULL DEFAULT '{}',
  status       text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'closed')),
  outcome      text CHECK (outcome IN ('delivered', 'miscarriage', 'termination')),
  outcome_on   date,
  created_by   uuid NOT NULL REFERENCES staff(id),
  created_at   timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT pregnancy_episodes_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT pregnancy_episodes_closed CHECK ((status = 'closed') = (outcome IS NOT NULL AND outcome_on IS NOT NULL))
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_pregnancy_episodes_active ON pregnancy_episodes (tenant_id, patient_id) WHERE status = 'active';
SELECT enforce_tenant_rls('pregnancy_episodes');

CREATE TABLE IF NOT EXISTS anc_schedule_items (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  episode_id     uuid NOT NULL REFERENCES pregnancy_episodes(id),
  code           text NOT NULL CHECK (length(code) BETWEEN 1 AND 40),
  schedule_version text NOT NULL,
  due_from       date NOT NULL,
  due_to         date NOT NULL,
  status         text NOT NULL DEFAULT 'due' CHECK (status IN ('due', 'completed', 'past_window')),
  completed_on   date,
  appointment_id uuid,
  CONSTRAINT anc_schedule_items_window CHECK (due_to >= due_from),
  CONSTRAINT anc_schedule_items_code_uq UNIQUE (episode_id, code)
);
CREATE INDEX IF NOT EXISTS idx_anc_items_due ON anc_schedule_items (tenant_id, due_to) WHERE status = 'due';
SELECT enforce_tenant_rls('anc_schedule_items');

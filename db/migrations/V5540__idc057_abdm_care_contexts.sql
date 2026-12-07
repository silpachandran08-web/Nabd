SET lock_timeout = '5s';
-- IDC-057 (ABDM M2, HIP side). abdm_care_contexts: one row per closed visit (encounter) of a patient with a verified ABHA, linked at the ABDM
-- gateway by a worker outside any DB transaction (pending -> sending -> linked, failed with backoff for 24 h, then dead). 'skipped' = the patient
-- opted out of health-information exchange; the row exists so the skip is auditable and is never offered in discovery. reference = the encounter id
-- (the same reference a lab care context of that encounter uses); display is "OPD visit <date>, <facility>", no clinical content.
-- abdm_link_requests: a patient-initiated link started at the gateway (link/init) and finished by link/confirm. link_ref is a random single-use
-- reference bound to one patient and the care-context references offered, with a short expiry; request_id makes a repeated init idempotent.
CREATE TABLE abdm_care_contexts (
  id               uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id        uuid NOT NULL REFERENCES tenants(id),
  patient_id       uuid NOT NULL REFERENCES patients(id),
  encounter_id     uuid NOT NULL,
  abha_address_hash text,
  reference        text NOT NULL CHECK (length(reference) BETWEEN 1 AND 100),
  display          text NOT NULL CHECK (length(display) BETWEEN 1 AND 300),
  link_status      text NOT NULL DEFAULT 'pending' CHECK (link_status IN ('pending','sending','linked','failed','dead','skipped')),
  attempts         integer NOT NULL DEFAULT 0,
  last_error       text,
  next_attempt_at  timestamptz NOT NULL DEFAULT now(),
  linked_at        timestamptz,
  created_at       timestamptz NOT NULL DEFAULT now(),
  updated_at       timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT abdm_care_contexts_encounter_unique UNIQUE (tenant_id, encounter_id)
);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_abdm_care_contexts_due ON abdm_care_contexts (tenant_id, next_attempt_at) WHERE link_status IN ('pending','failed','sending');
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_abdm_care_contexts_patient ON abdm_care_contexts (tenant_id, patient_id);
SELECT enforce_tenant_rls('abdm_care_contexts');

CREATE TABLE abdm_link_requests (
  id          uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id   uuid NOT NULL REFERENCES tenants(id),
  request_id  text NOT NULL CHECK (length(request_id) BETWEEN 1 AND 100),
  link_ref    text NOT NULL CHECK (length(link_ref) BETWEEN 16 AND 100),
  patient_id  uuid NOT NULL REFERENCES patients(id),
  refs        text[] NOT NULL,
  expires_at  timestamptz NOT NULL,
  used_at     timestamptz,
  created_at  timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT abdm_link_requests_request_unique UNIQUE (tenant_id, request_id),
  CONSTRAINT abdm_link_requests_ref_unique UNIQUE (tenant_id, link_ref)
);
SELECT enforce_tenant_rls('abdm_link_requests');
SELECT nabd_adopt_definer_functions();

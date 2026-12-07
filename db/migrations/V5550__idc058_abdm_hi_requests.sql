SET lock_timeout = '5s';
-- IDC-058: one row per ABDM health-information request the clinic receives as a HIP. The request is answered only after the clinic's own review
-- (AWAITING_REVIEW -> RELEASED by the treating doctor, or by the privacy officer once ESCALATED), then pushed encrypted to the HIU. Nothing here is
-- clinical content: the bundle is rebuilt from the consent artefact at every push attempt and never stored. artefact_id is the consent-plane artefact
-- (another database: no foreign key). The HIU's public key and nonce are public values and are kept so a retry can encrypt again.
CREATE TABLE abdm_hi_requests (
  tenant_id       uuid NOT NULL REFERENCES tenants(id),
  id              uuid NOT NULL DEFAULT gen_random_uuid(),
  transaction_id  text NOT NULL CHECK (length(transaction_id) BETWEEN 1 AND 100),
  consent_ref     text NOT NULL CHECK (length(consent_ref) BETWEEN 1 AND 100),
  artefact_id     uuid NOT NULL,
  patient_id      uuid NOT NULL REFERENCES patients(id),
  hi_types        text[] NOT NULL CHECK (cardinality(hi_types) >= 1),
  date_from       timestamptz NOT NULL,
  date_to         timestamptz NOT NULL,
  data_push_url   text NOT NULL CHECK (length(data_push_url) <= 500),
  hiu_public_key  text NOT NULL CHECK (length(hiu_public_key) <= 400),
  hiu_nonce       text NOT NULL CHECK (length(hiu_nonce) <= 100),
  hiu_key_expiry  timestamptz NOT NULL,
  status          text NOT NULL CHECK (status IN ('AWAITING_REVIEW', 'ESCALATED', 'RELEASED', 'DENIED', 'PUSHED', 'FAILED', 'TIMED_OUT')),
  review_due_at   timestamptz NOT NULL,
  escalate_at     timestamptz NOT NULL,
  escalated_at    timestamptz,
  decided_by      uuid,
  decided_at      timestamptz,
  attempts        int NOT NULL DEFAULT 0,
  next_attempt_at timestamptz,
  access_logged   boolean NOT NULL DEFAULT false,
  pushed_at       timestamptz,
  notified_at     timestamptz,
  failure_code    text CHECK (failure_code IS NULL OR failure_code ~ '^[a-z0-9-]{1,60}$'),
  created_at      timestamptz NOT NULL DEFAULT now(),
  updated_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, id),
  UNIQUE (tenant_id, transaction_id),
  CHECK (date_from < date_to)
);
CREATE INDEX idx_abdm_hi_requests_open ON abdm_hi_requests (tenant_id, status, review_due_at);
SELECT enforce_tenant_rls('abdm_hi_requests');

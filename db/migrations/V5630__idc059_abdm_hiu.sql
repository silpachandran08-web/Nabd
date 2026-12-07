SET lock_timeout = '5s';
-- IDC-059: the clinic as an ABDM HIU. abdm_hiu_requests = one consent request the treating doctor raised for a patient's records held at other (non-Nabd)
-- facilities, tracked from QUEUED to RECEIVED (or DENIED / EXPIRED / REVOKED / FAILED). pending_request_id is the REQUEST-ID of the gateway call currently in
-- flight: the gateway's callback names that, not a clinic, so a SECURITY DEFINER function resolves the clinic (ids only; the caller then enters the
-- clinic's own scope). hiu_private_key is the one-time Curve25519 private key of the data request, sealed with FieldCipher and cleared once the data
-- arrived. abdm_hiu_records = the clinical items parsed from the decrypted FHIR bundle, kept only until erase_at (the consent's dataEraseAt, capped by the
-- clinic's view retention) or the patient's revocation, then deleted.
CREATE TABLE abdm_hiu_requests (
  tenant_id          uuid NOT NULL REFERENCES tenants(id),
  id                 uuid NOT NULL DEFAULT gen_random_uuid(),
  patient_id         uuid NOT NULL REFERENCES patients(id),
  requested_by       uuid NOT NULL,
  purpose_code       text NOT NULL CHECK (purpose_code ~ '^[A-Za-z0-9_.-]{1,64}$'),
  hi_types           text[] NOT NULL CHECK (cardinality(hi_types) >= 1),
  date_from          timestamptz NOT NULL,
  date_to            timestamptz NOT NULL,
  expiry             timestamptz NOT NULL,
  status             text NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED', 'REQUESTED', 'GRANTED', 'FETCHED', 'DATA_REQUESTED', 'RECEIVED', 'DENIED', 'EXPIRED', 'REVOKED', 'FAILED')),
  pending_request_id uuid,
  consent_request_id text CHECK (consent_request_id IS NULL OR length(consent_request_id) BETWEEN 1 AND 100),
  consent_id         text CHECK (consent_id IS NULL OR length(consent_id) BETWEEN 1 AND 100),
  granted_from       timestamptz,
  granted_to         timestamptz,
  erase_at           timestamptz,
  transaction_id     text CHECK (transaction_id IS NULL OR length(transaction_id) BETWEEN 1 AND 100),
  hiu_private_key    bytea,
  hiu_public_key     text CHECK (hiu_public_key IS NULL OR length(hiu_public_key) <= 100),
  hiu_nonce          text CHECK (hiu_nonce IS NULL OR length(hiu_nonce) <= 100),
  hiu_key_expiry     timestamptz,
  attempts           int NOT NULL DEFAULT 0,
  next_attempt_at    timestamptz,
  failure_code       text CHECK (failure_code IS NULL OR failure_code ~ '^[a-z0-9-]{1,60}$'),
  received_at        timestamptz,
  records_erased_at  timestamptz,
  created_at         timestamptz NOT NULL DEFAULT now(),
  updated_at         timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, id),
  UNIQUE (tenant_id, transaction_id),
  CHECK (date_from < date_to)
);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_abdm_hiu_requests_patient ON abdm_hiu_requests (tenant_id, patient_id, created_at DESC);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_abdm_hiu_requests_work ON abdm_hiu_requests (tenant_id, status, next_attempt_at);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_abdm_hiu_requests_pending ON abdm_hiu_requests (pending_request_id) WHERE pending_request_id IS NOT NULL;
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_abdm_hiu_requests_consent_request ON abdm_hiu_requests (consent_request_id) WHERE consent_request_id IS NOT NULL;
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_abdm_hiu_requests_transaction ON abdm_hiu_requests (transaction_id) WHERE transaction_id IS NOT NULL;
SELECT enforce_tenant_rls('abdm_hiu_requests');

CREATE TABLE abdm_hiu_records (
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  id             uuid NOT NULL DEFAULT gen_random_uuid(),
  request_id     uuid NOT NULL,
  patient_id     uuid NOT NULL REFERENCES patients(id),
  care_context   text CHECK (care_context IS NULL OR length(care_context) <= 100),
  resource_type  text NOT NULL CHECK (resource_type ~ '^[A-Za-z]{1,40}$'),
  title          text CHECK (title IS NULL OR length(title) <= 300),
  effective_at   timestamptz,
  body           jsonb NOT NULL,
  erase_at       timestamptz NOT NULL,
  created_at     timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, id),
  FOREIGN KEY (tenant_id, request_id) REFERENCES abdm_hiu_requests (tenant_id, id) ON DELETE CASCADE
);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_abdm_hiu_records_request ON abdm_hiu_records (tenant_id, request_id, effective_at DESC);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_abdm_hiu_records_erase ON abdm_hiu_records (tenant_id, erase_at);
SELECT enforce_tenant_rls('abdm_hiu_records');

-- The gateway's callback names a request, a consent request or a transaction, not a clinic: this resolves the clinic after the gateway signature (or, for the
-- data push, the encrypted payload) is checked. Ids only; p_kind is 'request' | 'consent-request' | 'transaction'; anything else, or a malformed uuid, is NULL.
CREATE FUNCTION abdm_hiu_tenant_for(p_kind text, p_ref text)
RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT tenant_id FROM abdm_hiu_requests
   WHERE (p_kind = 'request' AND p_ref ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' AND pending_request_id = CASE WHEN p_ref ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN p_ref::uuid END)
      OR (p_kind = 'consent-request' AND consent_request_id = p_ref)
      OR (p_kind = 'transaction' AND transaction_id = p_ref)
   LIMIT 1
$$;
REVOKE ALL ON FUNCTION abdm_hiu_tenant_for(text, text) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION abdm_hiu_tenant_for(text, text) TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();

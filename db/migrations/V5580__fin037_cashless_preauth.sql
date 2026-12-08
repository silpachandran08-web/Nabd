SET lock_timeout = '5s';
-- FIN-037: cashless pre-authorisation and enhancement through a claims middleware partner (NHCX / TPA). Owned by insurance.
-- preauth_requests: one row per pre-auth (parent_id NULL) or enhancement (parent_id = the approved pre-auth). Amounts are minor units of
-- the clinic's region currency (currency is copied from regions at creation, never typed). status 'draft' = not yet accepted by the
-- partner (queued: the worker retries at next_attempt_at, the desk is never blocked); a queued resubmission after an insurer query is
-- also 'draft' with external_ref set.
CREATE TABLE preauth_requests (
  id              uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id       uuid NOT NULL REFERENCES tenants (id),
  patient_id      uuid NOT NULL REFERENCES patients (id),
  visit_id        uuid,
  policy_id       uuid NOT NULL REFERENCES patient_policies (id),
  payer_id        uuid NOT NULL REFERENCES insurance_payers (id),
  parent_id       uuid REFERENCES preauth_requests (id),
  partner         text,
  external_ref    text,
  status          text NOT NULL DEFAULT 'draft',
  diagnosis_codes text[] NOT NULL DEFAULT '{}',
  procedures      jsonb NOT NULL DEFAULT '[]'::jsonb,
  reason          text,
  requested_minor bigint NOT NULL,
  approved_minor  bigint,
  currency        char(3) NOT NULL,
  document_ids    uuid[] NOT NULL DEFAULT '{}',
  query_text      text,
  sla_due_at      timestamptz,
  attempts        int NOT NULL DEFAULT 0,
  next_attempt_at timestamptz,
  next_poll_at    timestamptz,
  last_error      text,
  decided_at      timestamptz,
  created_by      uuid NOT NULL REFERENCES staff (id),
  created_at      timestamptz NOT NULL DEFAULT now(),
  updated_at      timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT preauth_requests_status_ck CHECK (status IN ('draft', 'submitted', 'queried', 'approved', 'partially_approved', 'rejected', 'cancelled', 'expired')),
  CONSTRAINT preauth_requests_amounts_ck CHECK (requested_minor > 0 AND (approved_minor IS NULL OR approved_minor >= 0))
);
CREATE INDEX idx_preauth_requests_board ON preauth_requests (tenant_id, status, sla_due_at);
CREATE INDEX idx_preauth_requests_patient ON preauth_requests (tenant_id, patient_id, created_at DESC);
CREATE INDEX idx_preauth_requests_parent ON preauth_requests (parent_id) WHERE parent_id IS NOT NULL;
CREATE INDEX idx_preauth_requests_due ON preauth_requests (next_attempt_at) WHERE status = 'draft' AND next_attempt_at IS NOT NULL;
CREATE INDEX idx_preauth_requests_poll ON preauth_requests (next_poll_at) WHERE status = 'submitted' AND next_poll_at IS NOT NULL;
-- The partner's reference names one request across clinics (the webhook carries no tenant): unique per partner.
CREATE UNIQUE INDEX uq_preauth_requests_ref ON preauth_requests (partner, external_ref) WHERE external_ref IS NOT NULL;
-- One open pre-auth per visit and policy (409 OPEN_PREAUTH_EXISTS); an enhancement is open on its own, one per parent.
CREATE UNIQUE INDEX uq_preauth_requests_open_root ON preauth_requests (tenant_id, visit_id, policy_id)
  WHERE parent_id IS NULL AND visit_id IS NOT NULL AND status IN ('draft', 'submitted', 'queried');
CREATE UNIQUE INDEX uq_preauth_requests_open_child ON preauth_requests (parent_id)
  WHERE parent_id IS NOT NULL AND status IN ('draft', 'submitted', 'queried');
SELECT enforce_tenant_rls('preauth_requests');

-- Append-only history: what was sent, what the insurer answered, who acted. message holds the insurer's question or the desk's answer
-- (clinical-adjacent free text: classified phi). event_key is the partner's event id: a redelivered webhook is stored once.
CREATE TABLE preauth_events (
  id                 uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id          uuid NOT NULL REFERENCES tenants (id),
  preauth_id         uuid NOT NULL REFERENCES preauth_requests (id),
  kind               text NOT NULL,
  event_key          text,
  message            text,
  document_ids       uuid[] NOT NULL DEFAULT '{}',
  approved_minor     bigint,
  payload_object_key text,
  actor_id           uuid,
  created_at         timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_preauth_events_preauth ON preauth_events (tenant_id, preauth_id, created_at);
CREATE UNIQUE INDEX uq_preauth_events_key ON preauth_events (preauth_id, event_key) WHERE event_key IS NOT NULL;
SELECT enforce_tenant_rls('preauth_events');

-- Government-scheme (AB-PMJAY) package list per payer: loaded by the clinic from the scheme's own published list (no rates are seeded
-- here). A procedure whose code is not in the payer's list is flagged outside the package before submission.
CREATE TABLE payer_packages (
  id         uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id  uuid NOT NULL REFERENCES tenants (id),
  payer_id   uuid NOT NULL REFERENCES insurance_payers (id),
  code       text NOT NULL,
  name       text NOT NULL,
  rate_minor bigint NOT NULL CHECK (rate_minor >= 0),
  created_by uuid NOT NULL REFERENCES staff (id),
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_payer_packages_code ON payer_packages (tenant_id, payer_id, lower(code));
SELECT enforce_tenant_rls('payer_packages');

-- Region data (no region literal in code): which pre-auth scheme the market's middleware speaks, and the insurer decision-time target in
-- minutes. India: scheme 'nhcx', 60 minutes (the IRDAI 1 hour target named in FIN-037; compliance to confirm the figure before go-live).
ALTER TABLE regions ADD COLUMN preauth_scheme text;
ALTER TABLE regions ADD COLUMN preauth_sla_minutes int;
ALTER TABLE regions ADD CONSTRAINT regions_preauth_sla_pos CHECK (preauth_sla_minutes IS NULL OR preauth_sla_minutes > 0) NOT VALID;
UPDATE regions SET preauth_scheme = 'nhcx', preauth_sla_minutes = 60 WHERE code = 'IN';

-- The partner's webhook names a request, not a clinic: this resolves the clinic after the HMAC is verified, and the worker asks which clinics
-- have a submission or poll due before entering each clinic's own scope (claim_due_plan_changes precedent, V3061). Ids only.
CREATE FUNCTION preauth_tenant_for_ref(p_partner text, p_ref text)
RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT tenant_id FROM preauth_requests WHERE partner = p_partner AND external_ref = p_ref
$$;
REVOKE ALL ON FUNCTION preauth_tenant_for_ref(text, text) FROM PUBLIC;

CREATE FUNCTION preauth_due_tenants(p_now timestamptz)
RETURNS TABLE (tenant_id uuid)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT DISTINCT r.tenant_id
    FROM preauth_requests r
   WHERE (r.status = 'draft' AND r.next_attempt_at <= p_now)
      OR (r.status = 'submitted' AND r.next_poll_at <= p_now)
$$;
REVOKE ALL ON FUNCTION preauth_due_tenants(timestamptz) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION preauth_tenant_for_ref(text, text) TO nabd_app;
    GRANT EXECUTE ON FUNCTION preauth_due_tenants(timestamptz) TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();

SET lock_timeout = '5s';
-- FIN-038: cashless claims (module insurance), shared by all markets. A claim is the final bill's payer share sent to the payer
-- through the market's claims adapter, tracked to settlement. The money it collects is posted through billing's payer ledger
-- (invoice_payer_payments); nothing here writes an invoice. preauth_id is a loose reference to the FIN-037 pre-auth (no FK: that
-- table ships on another branch; the insurance module verifies it through the ApprovedPreauthSource port).
CREATE TABLE claims (
  id             uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  invoice_id     uuid NOT NULL REFERENCES invoices (id),
  patient_id     uuid NOT NULL REFERENCES patients (id),
  preauth_id     uuid,
  payer_id       uuid NOT NULL REFERENCES insurance_payers (id),
  market         char(2) NOT NULL REFERENCES regions (code),
  external_ref   text CHECK (length(external_ref) <= 120),
  status         text NOT NULL DEFAULT 'draft'
                 CHECK (status IN ('draft', 'scrub_failed', 'submitted', 'under_review', 'queried', 'approved', 'partially_paid',
                                   'settled', 'rejected', 'resubmitted', 'written_off')),
  claimed_minor  bigint NOT NULL CHECK (claimed_minor > 0),
  approved_minor bigint CHECK (approved_minor IS NULL OR approved_minor >= 0),
  paid_minor     bigint NOT NULL DEFAULT 0 CHECK (paid_minor >= 0),
  deducted_minor bigint NOT NULL DEFAULT 0 CHECK (deducted_minor >= 0),
  currency       char(3) NOT NULL,
  document_ids   uuid[] NOT NULL DEFAULT '{}',
  failure_reason text CHECK (length(failure_reason) <= 500),
  submitted_at   timestamptz,
  settled_at     timestamptz,
  created_by     uuid NOT NULL REFERENCES staff (id),
  created_at     timestamptz NOT NULL DEFAULT now(),
  updated_at     timestamptz NOT NULL DEFAULT now(),
  -- zero double-settlement: what was paid plus what was deducted can never exceed what was claimed
  CONSTRAINT claims_settled_within_claimed CHECK (paid_minor + deducted_minor <= claimed_minor),
  CONSTRAINT claims_one_per_invoice_payer UNIQUE (tenant_id, invoice_id, payer_id)
);
CREATE INDEX idx_claims_status ON claims (tenant_id, status, submitted_at);
CREATE INDEX idx_claims_payer ON claims (tenant_id, payer_id);
SELECT enforce_tenant_rls('claims');

CREATE TABLE claim_lines (
  id              uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id       uuid NOT NULL REFERENCES tenants (id),
  claim_id        uuid NOT NULL REFERENCES claims (id),
  invoice_line_id uuid NOT NULL,
  code_system     text NOT NULL DEFAULT 'charge_catalogue',
  code            text NOT NULL CHECK (length(code) <= 64),
  claimed_minor   bigint NOT NULL CHECK (claimed_minor >= 0),
  approved_minor  bigint CHECK (approved_minor IS NULL OR approved_minor >= 0),
  denial_code     text CHECK (length(denial_code) <= 64)
);
CREATE INDEX idx_claim_lines_claim ON claim_lines (tenant_id, claim_id);
SELECT enforce_tenant_rls('claim_lines');

-- One row per remittance or rejection notice. (claim_id, settlement_ref) is the idempotency key: the insurer's remittance /
-- notice reference, so a redelivered or retried one changes nothing.
CREATE TABLE claim_settlements (
  id             uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  claim_id       uuid NOT NULL REFERENCES claims (id),
  settlement_ref text NOT NULL CHECK (btrim(settlement_ref) <> '' AND length(settlement_ref) <= 100),
  kind           text NOT NULL CHECK (kind IN ('settlement', 'rejection')),
  paid_minor     bigint NOT NULL CHECK (paid_minor >= 0),
  deduction_minor bigint NOT NULL CHECK (deduction_minor >= 0),
  recorded_by    uuid REFERENCES staff (id),
  recorded_at    timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT claim_settlements_ref_uq UNIQUE (tenant_id, claim_id, settlement_ref)
);
SELECT enforce_tenant_rls('claim_settlements');

-- What the payer did not pay, with its reasons, waiting for the desk's decision (bill the patient / write off / appeal: FIN-044 UI).
-- Only 'pending' is written here; the amount never reaches the patient's balance until someone decides.
CREATE TABLE claim_deductions (
  id            uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id     uuid NOT NULL REFERENCES tenants (id),
  claim_id      uuid NOT NULL REFERENCES claims (id),
  settlement_id uuid NOT NULL REFERENCES claim_settlements (id),
  amount_minor  bigint NOT NULL CHECK (amount_minor > 0),
  reason_code   text NOT NULL CHECK (length(reason_code) <= 64),
  reason        text CHECK (length(reason) <= 500),
  decision      text NOT NULL DEFAULT 'pending' CHECK (decision IN ('pending', 'bill_patient', 'write_off', 'appeal')),
  created_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_claim_deductions_queue ON claim_deductions (tenant_id, decision, created_at);
CREATE INDEX idx_claim_deductions_claim ON claim_deductions (tenant_id, claim_id);
SELECT enforce_tenant_rls('claim_deductions');

-- The claim's timeline: status changes, insurer queries and the desk's answers (the same thread as the pre-auth: thread = the claim's
-- preauth_id when it has one). Append-only. event_ref dedupes a redelivered partner event.
CREATE TABLE claim_events (
  id         uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id  uuid NOT NULL REFERENCES tenants (id),
  claim_id   uuid NOT NULL REFERENCES claims (id),
  kind       text NOT NULL CHECK (kind IN ('submitted', 'status', 'query', 'reply', 'settlement', 'rejection')),
  from_status text,
  to_status  text,
  message    text CHECK (length(message) <= 2000),
  event_ref  text CHECK (length(event_ref) <= 120),
  actor_id   uuid REFERENCES staff (id),
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_claim_events_claim ON claim_events (tenant_id, claim_id, created_at);
CREATE UNIQUE INDEX uq_claim_events_ref ON claim_events (tenant_id, claim_id, event_ref) WHERE event_ref IS NOT NULL;
SELECT enforce_tenant_rls('claim_events');

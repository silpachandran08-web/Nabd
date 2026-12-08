SET lock_timeout = '5s';
-- PLG-LIVE (India self-serve go-live gate): the registrations a clinic asserts about itself (GSTIN, PAN, NMC / State Council,
-- drug licence, lab registration, clinical-establishment registration). Operator-owned platform table, no tenant RLS (like
-- master.trial_signups): the app filters by tenant_id and the operator console reads across tenants. A row lands as
-- 'format_valid' (checksum / pattern only); only an operator moves it to 'verified' or 'rejected'. Retained for tax and
-- regulatory reasons: never erased on a data-subject request (business identifiers, not clinical data).
-- subject_staff_id: the clinician an nmc_reg / state_council_reg belongs to (the same zero-uuid sentinel for the other kinds).
CREATE TABLE master.tenant_verifications (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id        uuid NOT NULL REFERENCES tenants(id),
  kind             text NOT NULL CHECK (kind IN ('nmc_reg','state_council_reg','drug_licence','lab_reg','gstin','pan','cea_reg')),
  subject_staff_id uuid NOT NULL DEFAULT '00000000-0000-0000-0000-000000000000',
  number           text NOT NULL CHECK (length(number) BETWEEN 3 AND 40),
  state            text CHECK (length(state) <= 40),
  status           text NOT NULL DEFAULT 'format_valid' CHECK (status IN ('format_valid','verified','rejected')),
  reject_reason    text CHECK (length(reject_reason) <= 300),
  submitted_by     uuid NOT NULL,
  verified_by      uuid REFERENCES master.operators(id),
  verified_at      timestamptz,
  created_at       timestamptz NOT NULL DEFAULT now(),
  updated_at       timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, kind, subject_staff_id),
  CHECK ((status = 'verified') = (verified_by IS NOT NULL)),
  CHECK ((status = 'rejected') = (reject_reason IS NOT NULL))
);
CREATE INDEX idx_tenant_verifications_queue ON master.tenant_verifications (status, created_at);

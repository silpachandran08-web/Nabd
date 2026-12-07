SET lock_timeout = '5s';
-- FIN-031 (FRD PAT-24, CGV-10, CEO-15): family and chronic-care membership plans. A plan is a "booking + check-in convenience plan", not a clinical
-- care contract. It stays draft until counsel's wording review reference is recorded (CHECK below and 422 WORDING_REVIEW_REQUIRED in the API).
-- Included entitlements are counted per enrolment (shared by every linked member); usage rows say which member used one and on which invoice line.

CREATE TABLE membership_plans (
  id                  uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id           uuid NOT NULL REFERENCES tenants(id),
  name                text NOT NULL,
  period              text NOT NULL CHECK (period IN ('monthly', 'annual')),
  price_minor         bigint NOT NULL CHECK (price_minor >= 0),
  currency            char(3) NOT NULL,
  entitlements        jsonb NOT NULL DEFAULT '[]'::jsonb,
  member_discounts    jsonb NOT NULL DEFAULT '[]'::jsonb,
  max_members         integer NOT NULL CHECK (max_members BETWEEN 1 AND 20),
  status              text NOT NULL DEFAULT 'draft' CHECK (status IN ('draft', 'on_sale', 'inactive')),
  wording_review_ref  text,
  created_by          uuid,
  created_at          timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT membership_plans_on_sale_needs_review CHECK (status <> 'on_sale' OR wording_review_ref IS NOT NULL) NOT VALID
);
ALTER TABLE membership_plans VALIDATE CONSTRAINT membership_plans_on_sale_needs_review;
SELECT enforce_tenant_rls('membership_plans');

CREATE TABLE membership_enrolments (
  id                 uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id          uuid NOT NULL REFERENCES tenants(id),
  plan_id            uuid NOT NULL REFERENCES membership_plans(id),
  holder_patient_id  uuid NOT NULL,
  period_start       date NOT NULL,
  period_end         date NOT NULL,
  status             text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'grace', 'lapsed', 'cancelled')),
  invoice_id         uuid,
  mandate_id         uuid,
  created_at         timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT membership_enrolments_holder_fk FOREIGN KEY (tenant_id, holder_patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT membership_enrolments_period CHECK (period_end >= period_start) NOT VALID
);
ALTER TABLE membership_enrolments VALIDATE CONSTRAINT membership_enrolments_period;
CREATE INDEX idx_membership_enrolments_holder ON membership_enrolments (tenant_id, holder_patient_id, status);
SELECT enforce_tenant_rls('membership_enrolments');

-- The holder is a member too (row written at enrolment).
CREATE TABLE membership_members (
  tenant_id     uuid NOT NULL REFERENCES tenants(id),
  enrolment_id  uuid NOT NULL REFERENCES membership_enrolments(id),
  patient_id    uuid NOT NULL,
  added_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, enrolment_id, patient_id),
  CONSTRAINT membership_members_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE INDEX idx_membership_members_patient ON membership_members (tenant_id, patient_id);
SELECT enforce_tenant_rls('membership_members');

-- One row per unit used. voided_at: the invoice it was used on was voided, the unit is back (rows are never deleted).
CREATE TABLE membership_usage (
  id                uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id         uuid NOT NULL REFERENCES tenants(id),
  enrolment_id      uuid NOT NULL REFERENCES membership_enrolments(id),
  patient_id        uuid NOT NULL,
  entitlement_code  text NOT NULL,
  invoice_id        uuid,
  invoice_line_id   uuid,
  used_at           timestamptz NOT NULL DEFAULT now(),
  voided_at         timestamptz,
  CONSTRAINT membership_usage_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE INDEX idx_membership_usage_enrolment ON membership_usage (tenant_id, enrolment_id, entitlement_code) WHERE voided_at IS NULL;
CREATE INDEX idx_membership_usage_invoice ON membership_usage (tenant_id, invoice_id);
SELECT enforce_tenant_rls('membership_usage');

-- The coded reason of every member discount on an invoice (ACC-007 'discount' kind; the same four markets as V2930).
INSERT INTO reason_code_catalogue (kind, code, market, labels, requires_note, sort)
SELECT 'discount', 'member', m.market,
       '{"en":"Membership","hi":"सदस्यता","kn":"ಸದಸ್ಯತ್ವ","te":"సభ్యత్వం","ar":"عضوية"}'::jsonb, false, 7
FROM (VALUES ('IN'),('AE'),('SA'),('QA')) AS m(market)
WHERE NOT EXISTS (SELECT 1 FROM reason_code_catalogue r WHERE r.kind = 'discount' AND r.code = 'member' AND r.market = m.market);

SELECT nabd_adopt_definer_functions();

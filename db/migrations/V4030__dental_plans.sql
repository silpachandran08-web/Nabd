SET lock_timeout = '5s';
-- CLN-051 (DENT-05/06): staged dental treatment plans (implant, crown, ortho/braces, general) with lab work, linked to an approved
-- estimate (FIN-030, V4000) and to a sold package (V27). Stage names, teeth and dates are what the dentist enters or what the
-- estimate item says; this schema holds no clinical content of its own.

CREATE TABLE dental_plans (
  id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id           uuid NOT NULL REFERENCES tenants (id),
  patient_id          uuid NOT NULL,
  kind                text NOT NULL CHECK (kind IN ('implant', 'crown', 'ortho', 'general')),
  status              text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'completed', 'cancelled')),
  estimate_id         uuid REFERENCES estimates (id),
  package_instance_id uuid REFERENCES package_instances (id),
  created_by          uuid NOT NULL,
  created_at          timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT dental_plans_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
-- one plan per estimate: creating it again returns the same plan
CREATE UNIQUE INDEX uq_dental_plans_estimate ON dental_plans (tenant_id, estimate_id) WHERE estimate_id IS NOT NULL;
CREATE INDEX idx_dental_plans_patient ON dental_plans (tenant_id, patient_id, status);
SELECT enforce_tenant_rls('dental_plans');

CREATE TABLE dental_plan_stages (
  id                          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id                   uuid NOT NULL REFERENCES tenants (id),
  plan_id                     uuid NOT NULL REFERENCES dental_plans (id),
  seq                         int NOT NULL CHECK (seq >= 1),
  name                        text NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
  teeth                       int[] NOT NULL DEFAULT '{}' CHECK (cardinality(teeth) <= 32),
  planned_on                  date,
  actual_on                   date,
  status                      text NOT NULL DEFAULT 'planned' CHECK (status IN ('planned', 'in_progress', 'done', 'skipped')),
  lab_partner                 text CHECK (length(lab_partner) <= 120),
  lab_status                  text CHECK (lab_status IN ('sent', 'due_back', 'received', 'remake')),
  due_back_on                 date,
  wire_change                 text CHECK (length(wire_change) <= 200),
  package_instance_item_id    uuid REFERENCES package_instance_items (id),
  redeemed                    boolean NOT NULL DEFAULT false,
  CONSTRAINT uq_dental_plan_stages_seq UNIQUE (plan_id, seq)
);
CREATE INDEX idx_dental_plan_stages_lab ON dental_plan_stages (tenant_id, lab_status, due_back_on);
SELECT enforce_tenant_rls('dental_plan_stages');

-- A braces plan is bookable through a package that is not sold at the desk (the invoice comes from the approved estimate), so the
-- package instance may exist without an invoice. Package screens read it with a LEFT JOIN.
ALTER TABLE package_instances ALTER COLUMN invoice_id DROP NOT NULL;

SET lock_timeout = '5s';
-- FIN-026: a package can be sold on 2-4 instalments (clinic credit; no interest, fee or lender). The sale is invoiced in full
-- at sale (tax_point 'at_sale', the default of CEO-08); the schedule tracks receivables, not new invoices. The plan is born
-- 'pending_agreement'; the patient's agreement (timestamp and channel) makes it 'active'; the instance's Payment-Pending
-- sub-state is derived (any instalment still 'due'), so there is no column to drift.
CREATE TABLE package_payment_plans (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id       uuid NOT NULL REFERENCES tenants(id),
  instance_id     uuid NOT NULL REFERENCES package_instances(id),
  kind            text NOT NULL CHECK (kind IN ('full', 'instalments', 'per_session')),
  total_minor     bigint NOT NULL CHECK (total_minor > 0),
  currency        char(3) NOT NULL,
  interval_days   int CHECK (interval_days BETWEEN 1 AND 90),
  agreed_at       timestamptz,
  agreed_channel  text CHECK (agreed_channel IN ('whatsapp', 'desk')),
  agreed_by       uuid REFERENCES staff(id),
  evidence_ref    text,
  tax_point       text NOT NULL DEFAULT 'at_sale' CHECK (tax_point IN ('at_sale', 'per_instalment')),
  status          text NOT NULL DEFAULT 'pending_agreement'
                    CHECK (status IN ('pending_agreement', 'active', 'completed', 'defaulted', 'cancelled')),
  created_at      timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, instance_id),
  CHECK ((agreed_at IS NULL) = (agreed_channel IS NULL))
);
SELECT enforce_tenant_rls('package_payment_plans');

CREATE TABLE package_instalments (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id       uuid NOT NULL REFERENCES tenants(id),
  plan_id         uuid NOT NULL REFERENCES package_payment_plans(id),
  seq             int NOT NULL CHECK (seq BETWEEN 1 AND 4),
  due_on          date NOT NULL,
  amount_minor    bigint NOT NULL CHECK (amount_minor > 0),
  status          text NOT NULL DEFAULT 'due' CHECK (status IN ('due', 'paid', 'failed', 'waived', 'cancelled')),
  attempts        int NOT NULL DEFAULT 0,
  payment_id      uuid REFERENCES invoice_payments(id),
  last_attempt_at timestamptz,
  paid_at         timestamptz,
  UNIQUE (tenant_id, plan_id, seq)
);
SELECT enforce_tenant_rls('package_instalments');
CREATE INDEX idx_package_instalments_status_due ON package_instalments (tenant_id, status, due_on);

ALTER TABLE package_instance_events DROP CONSTRAINT package_instance_events_event_type_check;
ALTER TABLE package_instance_events ADD CONSTRAINT package_instance_events_event_type_check CHECK (event_type IN (
  'sold', 'payment_received', 'invoice_issued', 'session_booked', 'session_redeemed',
  'expiry_warning_sent', 'extended', 'refunded', 'cancelled',
  'card_requested', 'session_nudge', 'grace_notice', 'session_released',
  'plan_agreed', 'instalment_paid', 'instalment_failed', 'defaulted', 'default_overridden', 'transferred', 'replaced')) NOT VALID;
ALTER TABLE package_instance_events VALIDATE CONSTRAINT package_instance_events_event_type_check;

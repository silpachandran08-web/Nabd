SET lock_timeout = '5s';
-- COM-045: a patient buys a treatment package in WhatsApp and pays by link. The order is the record of the purchase attempt: the
-- package instance (and its tax invoice) is created only when the gateway reports payment (PR-03), so a pending, expired or
-- cancelled order owns nothing. One order per payment intent (the unique index makes the payment webhook idempotent).
ALTER TABLE packages ADD COLUMN sell_on_whatsapp boolean NOT NULL DEFAULT false;

CREATE TABLE package_orders (
  id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id           uuid NOT NULL REFERENCES tenants(id),
  patient_id          uuid NOT NULL REFERENCES patients(id),
  package_id          uuid NOT NULL REFERENCES packages(id),
  amount_minor        bigint NOT NULL CHECK (amount_minor > 0),
  currency            char(3) NOT NULL,
  payment_intent_id   uuid REFERENCES payment_intents(id),
  status              text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'paid', 'expired', 'cancelled')),
  package_instance_id uuid REFERENCES package_instances(id),
  invoice_link_sent_at timestamptz,
  created_at          timestamptz NOT NULL DEFAULT now(),
  expires_at          timestamptz NOT NULL,
  paid_at             timestamptz,
  CHECK ((status = 'paid') = (package_instance_id IS NOT NULL))
);
SELECT enforce_tenant_rls('package_orders');
CREATE UNIQUE INDEX uq_package_orders_intent ON package_orders (payment_intent_id) WHERE payment_intent_id IS NOT NULL;
CREATE INDEX idx_package_orders_patient ON package_orders (tenant_id, patient_id, package_id, status);
CREATE UNIQUE INDEX uq_package_orders_instance ON package_orders (package_instance_id) WHERE package_instance_id IS NOT NULL;

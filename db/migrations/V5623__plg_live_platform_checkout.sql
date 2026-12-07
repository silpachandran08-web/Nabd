SET lock_timeout = '5s';
-- PLG-LIVE: Nabd's own subscription checkout (Razorpay Subscriptions). A checkout binds one owner confirmation (step_up_id, unique)
-- to one plan and one provider subscription; the webhook finds the clinic through provider_ref and never trusts the clinic id in the
-- payload. status: created -> activated (first successful charge) | failed.
CREATE TABLE master.platform_checkouts (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  plan_id      uuid NOT NULL REFERENCES master.plans(id),
  provider     text NOT NULL CHECK (provider IN ('razorpay')),
  provider_ref text NOT NULL UNIQUE,
  status       text NOT NULL DEFAULT 'created' CHECK (status IN ('created','activated','failed')),
  requested_by uuid NOT NULL,
  step_up_id   uuid NOT NULL UNIQUE,
  created_at   timestamptz NOT NULL DEFAULT now(),
  updated_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_platform_checkouts_tenant ON master.platform_checkouts (tenant_id, created_at);

-- Webhook de-duplication: the provider's event id is the key; a redelivery inserts nothing and changes nothing.
CREATE TABLE master.platform_payment_events (
  event_id    text PRIMARY KEY,
  provider    text NOT NULL,
  tenant_id   uuid REFERENCES tenants(id),
  event_type  text NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now()
);

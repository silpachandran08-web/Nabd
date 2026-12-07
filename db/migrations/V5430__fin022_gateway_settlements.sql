SET lock_timeout = '5s';
-- FIN-022: the gateway's daily settlement (what it paid into the clinic's bank) and its line items, matched to Nabd payments.
-- Expand-only. Money is minor units (bigint). The match result is stored per line; nothing here ever changes an invoice or payment.
CREATE TABLE gateway_settlements (
  id                     uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id              uuid NOT NULL REFERENCES tenants(id),
  provider               text NOT NULL,
  provider_settlement_id text NOT NULL,
  settled_on             date NOT NULL,
  gross_minor            bigint NOT NULL,
  fees_minor             bigint NOT NULL DEFAULT 0,
  tax_on_fees_minor      bigint NOT NULL DEFAULT 0,
  net_minor              bigint NOT NULL,
  currency               char(3) NOT NULL,
  fetched_at             timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT gateway_settlements_unique UNIQUE (tenant_id, provider, provider_settlement_id)
);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_gateway_settlements_day ON gateway_settlements (tenant_id, settled_on DESC, id);
SELECT enforce_tenant_rls('gateway_settlements');

CREATE TABLE gateway_settlement_lines (
  id               uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id        uuid NOT NULL REFERENCES tenants(id),
  settlement_id    uuid NOT NULL REFERENCES gateway_settlements(id),
  gateway_ref      text NOT NULL,
  amount_minor     bigint NOT NULL,
  fee_minor        bigint NOT NULL DEFAULT 0,
  tax_minor        bigint NOT NULL DEFAULT 0,
  kind             text NOT NULL CHECK (kind IN ('payment','refund','adjustment')),
  match_status     text NOT NULL DEFAULT 'pending' CHECK (match_status IN ('matched','mismatch','unknown','pending')),
  payment_id       uuid REFERENCES invoice_payments(id),
  nabd_amount_minor bigint,
  matched_at       timestamptz,
  CONSTRAINT gateway_settlement_lines_unique UNIQUE (tenant_id, settlement_id, kind, gateway_ref)
);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_gateway_settlement_lines_ref ON gateway_settlement_lines (tenant_id, gateway_ref);
-- migration-lint: allow MIG-001 new empty table, CONCURRENTLY hangs the Flyway transaction
CREATE INDEX idx_gateway_settlement_lines_settlement ON gateway_settlement_lines (tenant_id, settlement_id, match_status);
SELECT enforce_tenant_rls('gateway_settlement_lines');
SELECT nabd_adopt_definer_functions();

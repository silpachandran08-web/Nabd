SET lock_timeout = '5s';
-- PLT-062: the regional cell's idempotency record for the commands the Control Plane's provisioning saga sends it
-- (create tenant, one provisioning step, one compensation, one lifecycle move). The Idempotency-Key is the primary key, so a
-- retry after a dropped response finds the stored result and returns it instead of acting again (no second tenant).
-- It is claimed, acted on and completed in one transaction: a command that fails leaves no row, so the retry runs it afresh.
-- state is the cell's own working memory for later steps (owner and brand ids, the request that created the tenant);
-- result is exactly what the caller was answered. It sits in the master schema (operator plane, no tenant context: the
-- tenant row does not exist yet when create_tenant is claimed) and carries owner contact details only, never PHI.
CREATE TABLE master.provisioning_command_log (
  idempotency_key uuid PRIMARY KEY,
  step            text NOT NULL CHECK (step IN ('create_tenant', 'seed_presets', 'invite_owner', 'copy_config', 'go_live', 'compensate', 'lifecycle')),
  tenant_id       uuid NOT NULL,
  request_hash    text NOT NULL,
  state           jsonb NOT NULL DEFAULT '{}'::jsonb,
  result          jsonb NOT NULL DEFAULT '{}'::jsonb,
  created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX provisioning_command_log_tenant_idx ON master.provisioning_command_log (tenant_id, step, created_at DESC);

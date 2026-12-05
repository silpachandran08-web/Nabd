SET lock_timeout = '5s';
-- FIN-033: revenue-share rules per doctor (percent or fixed per service, effective-dated) and the monthly payout statement
-- the owner approves. Money is minor units (bigint); percent is numeric(5,2). An approved statement, its lines and its
-- adjustments are immutable (trigger below).

CREATE TABLE payout_rules (
  id             uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  doctor_id      uuid NOT NULL REFERENCES staff (id),
  scope          text NOT NULL CHECK (scope IN ('head', 'category', 'all')),
  scope_ref      text,
  basis          text NOT NULL CHECK (basis IN ('collected', 'billed')),
  percent        numeric(5,2) CHECK (percent >= 0 AND percent <= 100),
  fixed_minor    bigint CHECK (fixed_minor >= 0),
  effective_from date NOT NULL,
  effective_to   date,
  retired_at     timestamptz,
  created_by     uuid NOT NULL REFERENCES staff (id),
  created_at     timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT payout_rules_one_amount CHECK ((percent IS NULL) <> (fixed_minor IS NULL)),
  CONSTRAINT payout_rules_scope_ref CHECK ((scope = 'all') = (scope_ref IS NULL)),
  CONSTRAINT payout_rules_range CHECK (effective_to IS NULL OR effective_to >= effective_from)
);
CREATE INDEX idx_payout_rules_doctor ON payout_rules (tenant_id, doctor_id, effective_from);
SELECT enforce_tenant_rls('payout_rules');

CREATE TABLE payout_statements (
  id                    uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id             uuid NOT NULL REFERENCES tenants (id),
  doctor_id             uuid NOT NULL REFERENCES staff (id),
  period                text NOT NULL CHECK (period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
  status                text NOT NULL DEFAULT 'draft' CHECK (status IN ('draft', 'approved')),
  gross_minor           bigint NOT NULL DEFAULT 0,
  share_minor           bigint NOT NULL DEFAULT 0,
  adjustments_minor     bigint NOT NULL DEFAULT 0,
  currency              char(3) NOT NULL,
  approved_by           uuid REFERENCES staff (id),
  approved_at           timestamptz,
  approval_assertion_id uuid UNIQUE,
  created_at            timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, doctor_id, period),
  CONSTRAINT payout_statements_approved_both CHECK ((status = 'approved') = (approved_by IS NOT NULL AND approved_at IS NOT NULL))
);
SELECT enforce_tenant_rls('payout_statements');

CREATE TABLE payout_statement_lines (
  id                  uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id           uuid NOT NULL REFERENCES tenants (id),
  statement_id        uuid NOT NULL REFERENCES payout_statements (id) ON DELETE CASCADE,
  invoice_line_id     uuid REFERENCES invoice_line_items (id),
  credit_note_line_id uuid REFERENCES credit_note_lines (id),
  basis_minor         bigint NOT NULL,
  share_minor         bigint NOT NULL,
  rule_id             uuid NOT NULL REFERENCES payout_rules (id),
  CONSTRAINT payout_statement_lines_source CHECK ((invoice_line_id IS NULL) <> (credit_note_line_id IS NULL))
);
CREATE INDEX idx_payout_statement_lines_stmt ON payout_statement_lines (tenant_id, statement_id);
CREATE INDEX idx_payout_statement_lines_rule ON payout_statement_lines (tenant_id, rule_id);
SELECT enforce_tenant_rls('payout_statement_lines');

CREATE TABLE payout_statement_adjustments (
  id           uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id    uuid NOT NULL REFERENCES tenants (id),
  statement_id uuid NOT NULL REFERENCES payout_statements (id) ON DELETE CASCADE,
  amount_minor bigint NOT NULL CHECK (amount_minor <> 0),
  reason       text NOT NULL CHECK (length(btrim(reason)) > 0 AND length(reason) <= 500),
  created_by   uuid NOT NULL REFERENCES staff (id),
  created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_payout_statement_adjustments_stmt ON payout_statement_adjustments (tenant_id, statement_id);
SELECT enforce_tenant_rls('payout_statement_adjustments');

-- Immutability after approval: the statement may not change or be deleted once approved (the draft-to-approved update itself
-- passes because OLD is still a draft); its lines and adjustments may not be written, changed or deleted.
CREATE FUNCTION payout_statement_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE st text; sid uuid;
BEGIN
  IF TG_TABLE_NAME = 'payout_statements' THEN
    sid := OLD.id; st := OLD.status;
  ELSE
    sid := COALESCE(NEW.statement_id, OLD.statement_id);
    SELECT status INTO st FROM payout_statements WHERE id = sid;
  END IF;
  IF st = 'approved' THEN
    RAISE EXCEPTION 'payout statement % is approved and immutable', sid USING ERRCODE = 'P0001';
  END IF;
  RETURN COALESCE(NEW, OLD);
END $$;
CREATE TRIGGER trg_payout_statements_immutable BEFORE UPDATE OR DELETE ON payout_statements FOR EACH ROW EXECUTE FUNCTION payout_statement_immutable();
CREATE TRIGGER trg_payout_lines_immutable BEFORE INSERT OR UPDATE OR DELETE ON payout_statement_lines FOR EACH ROW EXECUTE FUNCTION payout_statement_immutable();
CREATE TRIGGER trg_payout_adjustments_immutable BEFORE INSERT OR UPDATE OR DELETE ON payout_statement_adjustments FOR EACH ROW EXECUTE FUNCTION payout_statement_immutable();
SELECT nabd_adopt_definer_functions();

SET lock_timeout = '5s';
-- W17 CI: the append-only/immutable delete triggers of PHL-046 (lab_sample_events) and FIN-033 (payout statements, lines,
-- adjustments) must stand aside for clinic erasure (ADM-016, V3420/V3920/V4120 pattern), or the erasure saga fails on them.
-- Insert/update guards are untouched; the delete guard is split out so only it carries the WHEN clause.
DROP TRIGGER IF EXISTS trg_lab_sample_events_no_delete ON lab_sample_events;
CREATE TRIGGER trg_lab_sample_events_no_delete BEFORE DELETE ON lab_sample_events
  FOR EACH ROW WHEN (NOT (COALESCE(current_setting('app.tenant_erasure', true), '') <> '' AND nabd_tenant_erasure_caller()))
  EXECUTE FUNCTION lab_sample_events_immutable();

DROP TRIGGER IF EXISTS trg_payout_statements_immutable ON payout_statements;
CREATE TRIGGER trg_payout_statements_immutable BEFORE UPDATE ON payout_statements FOR EACH ROW EXECUTE FUNCTION payout_statement_immutable();
CREATE TRIGGER trg_payout_statements_no_delete BEFORE DELETE ON payout_statements
  FOR EACH ROW WHEN (NOT (COALESCE(current_setting('app.tenant_erasure', true), '') <> '' AND nabd_tenant_erasure_caller()))
  EXECUTE FUNCTION payout_statement_immutable();

DROP TRIGGER IF EXISTS trg_payout_lines_immutable ON payout_statement_lines;
CREATE TRIGGER trg_payout_lines_immutable BEFORE INSERT OR UPDATE ON payout_statement_lines FOR EACH ROW EXECUTE FUNCTION payout_statement_immutable();
CREATE TRIGGER trg_payout_lines_no_delete BEFORE DELETE ON payout_statement_lines
  FOR EACH ROW WHEN (NOT (COALESCE(current_setting('app.tenant_erasure', true), '') <> '' AND nabd_tenant_erasure_caller()))
  EXECUTE FUNCTION payout_statement_immutable();

DROP TRIGGER IF EXISTS trg_payout_adjustments_immutable ON payout_statement_adjustments;
CREATE TRIGGER trg_payout_adjustments_immutable BEFORE INSERT OR UPDATE ON payout_statement_adjustments FOR EACH ROW EXECUTE FUNCTION payout_statement_immutable();
CREATE TRIGGER trg_payout_adjustments_no_delete BEFORE DELETE ON payout_statement_adjustments
  FOR EACH ROW WHEN (NOT (COALESCE(current_setting('app.tenant_erasure', true), '') <> '' AND nabd_tenant_erasure_caller()))
  EXECUTE FUNCTION payout_statement_immutable();

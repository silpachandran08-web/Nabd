SET lock_timeout = '5s';
-- CLN-034: nightly rollups of rx_alert_events (V3880) per clinic day and rule, for the owner's alert analytics and the CSO's
-- tier tuning. Written by the reporting projector (AlertRollupJob) inside each clinic's scope; the dashboards read these rows,
-- never rx_alert_events. Aggregates only: rule ids and reason codes, no patient, drug or allergen data (line_key and
-- warning_key are NOT copied). tier is the tier of the latest alert of that rule that day (a tier switch mid-day is rare).
CREATE TABLE IF NOT EXISTS alert_rollups_daily (
  tenant_id  uuid NOT NULL REFERENCES tenants(id),
  day        date NOT NULL,
  rule_id    text NOT NULL,
  kind       text NOT NULL,
  severity   text NOT NULL,
  tier       text NOT NULL,
  shown      int  NOT NULL DEFAULT 0,
  overridden int  NOT NULL DEFAULT 0,
  removed    int  NOT NULL DEFAULT 0,
  reasons    jsonb NOT NULL DEFAULT '{}'::jsonb,
  updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, day, rule_id)
);
SELECT enforce_tenant_rls('alert_rollups_daily');

-- The denominator of "interruptive per 20 Rx": signed prescriptions of the clinic day. One row per refreshed day (also 0),
-- which doubles as the "this day was projected" marker for the catch-up.
CREATE TABLE IF NOT EXISTS alert_rx_daily (
  tenant_id  uuid NOT NULL REFERENCES tenants(id),
  day        date NOT NULL,
  rx_count   int  NOT NULL DEFAULT 0,
  updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, day)
);
SELECT enforce_tenant_rls('alert_rx_daily');

-- Cross-tenant aggregates for the CSO console (platform token only, same precedent as claim_due_plan_changes V3061): the
-- functions return sums per rule, never a tenant id or a row of one clinic. tenants = how many clinics saw the rule.
CREATE OR REPLACE FUNCTION cds_alert_rollup_rules(p_from date, p_to date)
RETURNS TABLE (rule_id text, kind text, severity text, tier text, shown bigint, overridden bigint, removed bigint, tenants bigint, reasons jsonb)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT a.rule_id, a.kind, a.severity, a.tier, sum(a.shown)::bigint, sum(a.overridden)::bigint, sum(a.removed)::bigint,
         count(DISTINCT a.tenant_id)::bigint,
         COALESCE((SELECT jsonb_object_agg(r.k, r.n) FROM (
             SELECT j.key AS k, sum(j.value::int) AS n FROM alert_rollups_daily b, jsonb_each_text(b.reasons) j
              WHERE b.rule_id = a.rule_id AND b.tier = a.tier AND b.day BETWEEN p_from AND p_to GROUP BY j.key) r), '{}'::jsonb)
    FROM alert_rollups_daily a WHERE a.day BETWEEN p_from AND p_to
   GROUP BY a.rule_id, a.kind, a.severity, a.tier
$$;

CREATE OR REPLACE FUNCTION cds_alert_rollup_base(p_from date, p_to date)
RETURNS TABLE (kind text, severity text, tier text, shown bigint, overridden bigint, removed bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT a.kind, a.severity, a.tier, sum(a.shown)::bigint, sum(a.overridden)::bigint, sum(a.removed)::bigint
    FROM alert_rollups_daily a WHERE a.day BETWEEN p_from AND p_to GROUP BY a.kind, a.severity, a.tier
$$;

CREATE OR REPLACE FUNCTION cds_alert_rx_total(p_from date, p_to date) RETURNS bigint
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT COALESCE(sum(rx_count), 0)::bigint FROM alert_rx_daily WHERE day BETWEEN p_from AND p_to
$$;

REVOKE ALL ON FUNCTION cds_alert_rollup_rules(date, date), cds_alert_rollup_base(date, date), cds_alert_rx_total(date, date) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION cds_alert_rollup_rules(date, date), cds_alert_rollup_base(date, date), cds_alert_rx_total(date, date) TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();

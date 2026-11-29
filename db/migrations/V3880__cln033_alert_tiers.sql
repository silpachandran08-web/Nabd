SET lock_timeout = '5s';
-- CLN-033: how an Rx-pad warning is presented, per (kind, severity): interruptive (modal on add or sign, a reason is
-- required), required_decision (inline, a reason is required before sign) or advisory (inline, no reason).
--
-- Regional REFERENCE data like the CLN-019 drug master and the CLN-032 interaction knowledge base: no tenant_id, owned by
-- the migrator, SELECT-only for nabd_app, changed only through alert_tier_activate below (always with a Clinical Safety
-- Officer reference). A version stays in the table after it is superseded.
--
-- SAFETY FLOOR: the tier never lowers a safety gate that exists today. A (kind, severity) that needs a recorded decision
-- in code (allergy severe, every pregnancy and controlled warning, ddi / duplicate contraindicated and major) cannot be
-- set to advisory: alert_tier_activate refuses it and the application clamps it again when it reads. A tier may be
-- STRICTER than the floor. The floor is the one place SQL repeats what RxSafetyChecks / RxInteractionRules decide.

CREATE OR REPLACE FUNCTION alert_tier_floor(p_kind text, p_severity text) RETURNS text
  LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
  SELECT CASE
    WHEN p_kind = 'allergy' AND p_severity = 'severe' THEN 'required_decision'
    WHEN p_kind IN ('pregnancy', 'controlled') THEN 'required_decision'
    WHEN p_kind IN ('ddi', 'duplicate') AND p_severity IN ('contraindicated', 'major') THEN 'required_decision'
    ELSE 'advisory'
  END $$;

CREATE TABLE IF NOT EXISTS alert_tier_versions (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  region        text NOT NULL CHECK (region IN ('IN', 'SA', 'AE', 'QA')),
  version       int  NOT NULL CHECK (version >= 1),
  status        text NOT NULL CHECK (status IN ('active', 'superseded')),
  cso_ack_ref   text NOT NULL CHECK (btrim(cso_ack_ref) <> ''),
  created_by    text,
  activated_at  timestamptz NOT NULL DEFAULT now(),
  UNIQUE (region, version)
);
CREATE UNIQUE INDEX IF NOT EXISTS alert_tier_one_active ON alert_tier_versions (region) WHERE status = 'active';

CREATE TABLE IF NOT EXISTS alert_tiers (
  region   text NOT NULL,
  version  int  NOT NULL,
  kind     text NOT NULL CHECK (kind IN ('allergy', 'pregnancy', 'controlled', 'ddi', 'duplicate')),
  severity text NOT NULL CHECK (severity IN ('mild', 'moderate', 'severe', 'caution', 'contraindicated', 'major', 'minor')),
  tier     text NOT NULL CHECK (tier IN ('interruptive', 'required_decision', 'advisory')),
  PRIMARY KEY (region, version, kind, severity),
  FOREIGN KEY (region, version) REFERENCES alert_tier_versions (region, version) ON DELETE CASCADE,
  CONSTRAINT alert_tiers_floor CHECK (tier <> 'advisory' OR alert_tier_floor(kind, severity) = 'advisory')
);

-- Version 1 of every region reproduces TODAY's behaviour exactly, so this migration changes nothing a prescriber sees:
-- what needs a decision now keeps needing one (the most severe ones as interruptive), what is advisory now stays advisory.
-- NEEDS CSO REVIEW: the tier of each row is the CSO's to change by activating a new version.
INSERT INTO alert_tier_versions (region, version, status, cso_ack_ref, created_by)
SELECT r, 1, 'active', 'SEED-V3880 (current behaviour, needs CSO review)', 'migration V3880' FROM unnest(ARRAY['IN', 'SA', 'AE', 'QA']) r
ON CONFLICT (region, version) DO NOTHING;
INSERT INTO alert_tiers (region, version, kind, severity, tier)
SELECT r, 1, t.kind, t.severity, t.tier
  FROM unnest(ARRAY['IN', 'SA', 'AE', 'QA']) r,
       (VALUES ('allergy', 'severe', 'interruptive'), ('allergy', 'moderate', 'advisory'), ('allergy', 'mild', 'advisory'),
               ('pregnancy', 'severe', 'interruptive'), ('pregnancy', 'caution', 'required_decision'),
               ('controlled', 'caution', 'required_decision'),
               ('ddi', 'contraindicated', 'interruptive'), ('ddi', 'major', 'interruptive'),
               ('ddi', 'moderate', 'advisory'), ('ddi', 'minor', 'advisory'),
               ('duplicate', 'contraindicated', 'required_decision'), ('duplicate', 'major', 'required_decision'),
               ('duplicate', 'moderate', 'advisory'), ('duplicate', 'minor', 'advisory')) AS t (kind, severity, tier)
ON CONFLICT (region, version, kind, severity) DO NOTHING;

-- The version switch: one transaction. p_rows = [{"kind","severity","tier"}]. Outcomes: activated | cso_required | empty |
-- invalid (a row with an unknown kind, severity or tier, or a repeated pair) | below_floor (advisory where a decision is
-- required today).
CREATE OR REPLACE FUNCTION alert_tier_activate(p_region text, p_rows jsonb, p_cso text, p_by text)
  RETURNS TABLE (outcome text, version int, version_id uuid)
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
#variable_conflict use_column
DECLARE
  v_ver int;
  v_id uuid;
BEGIN
  IF p_cso IS NULL OR btrim(p_cso) = '' THEN
    RETURN QUERY SELECT 'cso_required'::text, NULL::int, NULL::uuid; RETURN;
  END IF;
  IF p_region NOT IN ('IN', 'SA', 'AE', 'QA') OR jsonb_typeof(p_rows) IS DISTINCT FROM 'array' OR jsonb_array_length(p_rows) = 0 THEN
    RETURN QUERY SELECT 'empty'::text, NULL::int, NULL::uuid; RETURN;
  END IF;
  IF EXISTS (SELECT 1 FROM jsonb_array_elements(p_rows) r
              WHERE r->>'kind' IS NULL OR r->>'kind' NOT IN ('allergy', 'pregnancy', 'controlled', 'ddi', 'duplicate')
                 OR r->>'severity' IS NULL OR r->>'severity' NOT IN ('mild', 'moderate', 'severe', 'caution', 'contraindicated', 'major', 'minor')
                 OR r->>'tier' IS NULL OR r->>'tier' NOT IN ('interruptive', 'required_decision', 'advisory'))
     OR (SELECT count(*) <> count(DISTINCT (r->>'kind', r->>'severity')) FROM jsonb_array_elements(p_rows) r) THEN
    RETURN QUERY SELECT 'invalid'::text, NULL::int, NULL::uuid; RETURN;
  END IF;
  IF EXISTS (SELECT 1 FROM jsonb_array_elements(p_rows) r
              WHERE r->>'tier' = 'advisory' AND alert_tier_floor(r->>'kind', r->>'severity') <> 'advisory') THEN
    RETURN QUERY SELECT 'below_floor'::text, NULL::int, NULL::uuid; RETURN;
  END IF;
  PERFORM pg_advisory_xact_lock(hashtext('alert_tiers:' || p_region));
  SELECT COALESCE(max(v.version), 0) + 1 INTO v_ver FROM alert_tier_versions v WHERE v.region = p_region;
  UPDATE alert_tier_versions v SET status = 'superseded' WHERE v.region = p_region AND v.status = 'active';
  INSERT INTO alert_tier_versions (region, version, status, cso_ack_ref, created_by) VALUES (p_region, v_ver, 'active', btrim(p_cso), p_by) RETURNING id INTO v_id;
  INSERT INTO alert_tiers (region, version, kind, severity, tier)
  SELECT p_region, v_ver, r->>'kind', r->>'severity', r->>'tier' FROM jsonb_array_elements(p_rows) r;
  RETURN QUERY SELECT 'activated'::text, v_ver, v_id;
END $$;

-- One row per warning shown on a line of a prescription, for the alert analytics of CLN-034. A row is opened when the
-- warning first appears on a saved draft (decision NULL = still open) and closed by the doctor's decision, by the line
-- being changed or removed, or at signing for an advisory one. item_id has no foreign key: a save re-inserts the lines,
-- so the row is keyed by the line's drug name (line_key) and the warning (warning_key) instead.
-- warning_key and line_key carry patient data (an allergen, a medicine); rule_id does not (see classification).
CREATE TABLE IF NOT EXISTS rx_alert_events (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(), -- shortcut: v4, not the v7 the append-heavy partitioning wants; partition by month later
  tenant_id          uuid NOT NULL REFERENCES tenants(id),
  prescription_id    uuid NOT NULL REFERENCES prescriptions(id),
  item_id            uuid,
  line_key           text NOT NULL,
  warning_key        text NOT NULL,
  rule_id            text NOT NULL,
  kind               text NOT NULL,
  severity           text NOT NULL,
  tier               text NOT NULL CHECK (tier IN ('interruptive', 'required_decision', 'advisory')),
  shown_at           timestamptz NOT NULL DEFAULT now(),
  decision           text CHECK (decision IN ('overridden', 'line_removed', 'line_changed', 'ignored_advisory')),
  reason_code        text,
  decided_by         uuid REFERENCES staff(id),
  decided_at         timestamptz,
  kb_version         text,
  dictionary_version text,
  UNIQUE (tenant_id, prescription_id, line_key, warning_key)
);
CREATE INDEX IF NOT EXISTS idx_rx_alert_events_rule ON rx_alert_events (tenant_id, rule_id, shown_at);
SELECT enforce_tenant_rls('rx_alert_events');

REVOKE ALL ON FUNCTION alert_tier_activate(text, jsonb, text, text) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON alert_tier_versions, alert_tiers FROM nabd_app;
    GRANT SELECT ON alert_tier_versions, alert_tiers TO nabd_app;
    GRANT EXECUTE ON FUNCTION alert_tier_activate(text, jsonb, text, text) TO nabd_app;
  END IF;
END $$;

SELECT nabd_adopt_definer_functions();

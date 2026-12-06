SET lock_timeout = '5s';
-- PHL-034 fixes (clinical-safety review W14).
-- 1. The idempotency key is scoped to the Rx: the same key on another Rx used to replay "ok" and write no claim (an unrecorded dispense).
-- 2. One ledger: an in-house fill of an Rx the clinic published is booked as a claim of its own tenant (exchange_rx_record_inhouse), so
--    exchange_rx_claim sees it; the in-house RxGate reads what OTHER pharmacies claimed (exchange_rx_claimed_elsewhere). Both lock the manifest row.
DO $$ DECLARE c text; BEGIN
  FOR c IN SELECT conname FROM pg_constraint WHERE conrelid = 'rx_dispense_claims'::regclass AND contype = 'u' LOOP
    EXECUTE format('ALTER TABLE rx_dispense_claims DROP CONSTRAINT %I', c);
  END LOOP;
END $$;
CREATE UNIQUE INDEX IF NOT EXISTS uq_rx_dispense_claims_key ON rx_dispense_claims (claimant_tenant_id, rx_id, idempotency_key, line_ref);

CREATE OR REPLACE FUNCTION exchange_rx_claim(p_rx uuid, p_key text, p_lines jsonb) RETURNS jsonb
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE
  v_t uuid := NULLIF(current_setting('app.tenant_id', true), '')::uuid;
  m rx_network_manifests%ROWTYPE;
  l jsonb;
  v_allow numeric;
  v_left numeric;
  v_any_open boolean := false;
  v_replay boolean;
  v_remaining jsonb;
  v_type text := 'exchange.rx.dispense_claimed.v1';
  v_region text;
  v_name text;
BEGIN
  IF v_t IS NULL THEN RAISE EXCEPTION 'no tenant bound' USING ERRCODE = '42501'; END IF;
  SELECT region_code, name INTO v_region, v_name FROM tenants WHERE id = v_t;
  IF jsonb_array_length(p_lines) = 0 OR (SELECT count(DISTINCT x->>'lineRef') FROM jsonb_array_elements(p_lines) x) <> jsonb_array_length(p_lines) THEN
    RETURN jsonb_build_object('result', 'unknown_line');
  END IF;
  SELECT * INTO m FROM rx_network_manifests WHERE rx_id = p_rx FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('result', 'not_found'); END IF;
  IF m.issuer_tenant_id = v_t THEN RETURN jsonb_build_object('result', 'own_tenant'); END IF;
  IF m.issuer_region <> v_region THEN RETURN jsonb_build_object('result', 'cross_region'); END IF;
  SELECT EXISTS (SELECT 1 FROM rx_dispense_claims WHERE rx_id = p_rx AND claimant_tenant_id = v_t AND idempotency_key = p_key) INTO v_replay;
  IF NOT v_replay THEN
    IF m.revoked_at IS NOT NULL THEN RETURN jsonb_build_object('result', 'revoked'); END IF;
    IF m.valid_until IS NOT NULL AND now() >= m.valid_until THEN RETURN jsonb_build_object('result', 'expired'); END IF;
    FOR l IN SELECT * FROM jsonb_array_elements(m.lines) LOOP
      SELECT (l->>'qty')::numeric - COALESCE(sum(c.qty), 0) INTO v_left FROM rx_dispense_claims c WHERE c.rx_id = p_rx AND c.line_ref = l->>'lineRef';
      IF v_left > 0 THEN v_any_open := true; END IF;
    END LOOP;
    IF NOT v_any_open THEN RETURN jsonb_build_object('result', 'already_dispensed'); END IF;
    FOR l IN SELECT * FROM jsonb_array_elements(p_lines) LOOP
      SELECT (x->>'qty')::numeric INTO v_allow FROM jsonb_array_elements(m.lines) x WHERE x->>'lineRef' = l->>'lineRef';
      IF NOT FOUND OR (l->>'qty')::numeric <= 0 THEN RETURN jsonb_build_object('result', 'unknown_line'); END IF;
      SELECT v_allow - COALESCE(sum(c.qty), 0) INTO v_left FROM rx_dispense_claims c WHERE c.rx_id = p_rx AND c.line_ref = l->>'lineRef';
      IF (l->>'qty')::numeric > v_left THEN RETURN jsonb_build_object('result', CASE WHEN v_left <= 0 THEN 'already_dispensed' ELSE 'exceeds_remaining' END); END IF;
    END LOOP;
    FOR l IN SELECT * FROM jsonb_array_elements(p_lines) LOOP
      INSERT INTO rx_dispense_claims (rx_id, issuer_tenant_id, claimant_tenant_id, claimant_display_name, line_ref, qty, idempotency_key)
      VALUES (p_rx, m.issuer_tenant_id, v_t, v_name, l->>'lineRef', (l->>'qty')::numeric, p_key);
    END LOOP;
    INSERT INTO outbox_events (tenant_id, event_type, payload, ce_type, ce_source, aggregate_id)
    VALUES (m.issuer_tenant_id, v_type, jsonb_build_object('tenantId', m.issuer_tenant_id, 'issuerTenantId', m.issuer_tenant_id,
            'rxId', p_rx, 'claimantPharmacy', v_name), v_type, 'core/exchange', p_rx);
  END IF;
  SELECT COALESCE(jsonb_agg(jsonb_build_object('lineRef', x->>'lineRef', 'remaining',
           (x->>'qty')::numeric - COALESCE((SELECT sum(c.qty) FROM rx_dispense_claims c WHERE c.rx_id = p_rx AND c.line_ref = x->>'lineRef'), 0))), '[]'::jsonb)
    INTO v_remaining FROM jsonb_array_elements(m.lines) x;
  RETURN jsonb_build_object('result', CASE WHEN v_replay THEN 'replay' ELSE 'ok' END, 'remaining', v_remaining);
END $$;

CREATE FUNCTION exchange_rx_claimed_elsewhere(p_line_refs text[]) RETURNS TABLE (line_ref text, qty numeric)
  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT c.line_ref, sum(c.qty) FROM rx_dispense_claims c
   WHERE c.line_ref = ANY (p_line_refs) AND c.issuer_tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid
     AND c.claimant_tenant_id <> c.issuer_tenant_id GROUP BY c.line_ref
$$;

-- Books an in-house fill (capped at what the manifest still has; a refill beyond it adds nothing). Returns the qty booked, 0 when the Rx was never published.
CREATE FUNCTION exchange_rx_record_inhouse(p_line_ref text, p_qty numeric) RETURNS numeric
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE
  v_t uuid := NULLIF(current_setting('app.tenant_id', true), '')::uuid;
  m rx_network_manifests%ROWTYPE;
  v_left numeric;
  v_name text;
BEGIN
  IF v_t IS NULL THEN RAISE EXCEPTION 'no tenant bound' USING ERRCODE = '42501'; END IF;
  SELECT * INTO m FROM rx_network_manifests
   WHERE issuer_tenant_id = v_t AND lines @> jsonb_build_array(jsonb_build_object('lineRef', p_line_ref)) FOR UPDATE;
  IF NOT FOUND THEN RETURN 0; END IF;
  SELECT (x->>'qty')::numeric - COALESCE((SELECT sum(c.qty) FROM rx_dispense_claims c WHERE c.rx_id = m.rx_id AND c.line_ref = p_line_ref), 0)
    INTO v_left FROM jsonb_array_elements(m.lines) x WHERE x->>'lineRef' = p_line_ref;
  v_left := LEAST(p_qty, v_left);
  IF v_left IS NULL OR v_left <= 0 THEN RETURN 0; END IF;
  SELECT name INTO v_name FROM tenants WHERE id = v_t;
  INSERT INTO rx_dispense_claims (rx_id, issuer_tenant_id, claimant_tenant_id, claimant_display_name, line_ref, qty, idempotency_key)
  VALUES (m.rx_id, v_t, v_t, v_name, p_line_ref, v_left, 'inhouse:' || gen_random_uuid());
  RETURN v_left;
END $$;

REVOKE ALL ON FUNCTION exchange_rx_claimed_elsewhere(text[]), exchange_rx_record_inhouse(text, numeric) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION exchange_rx_claimed_elsewhere(text[]), exchange_rx_record_inhouse(text, numeric) TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();

-- migration-lint: allow MIG-001 rx_dispense_claims is new in W14 and unapplied anywhere (our Flyway runs every file in a transaction, so CONCURRENTLY cannot be used)

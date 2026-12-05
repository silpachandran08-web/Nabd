SET lock_timeout = '5s';
-- PHL-034: a standalone pharmacy verifies and dispenses an e-Rx issued by another Nabd clinic. The exchange module owns two tables
-- that belong to no tenant (so no tenant RLS and no OR-widened policy): rx_network_manifests (what the issuing clinic published at
-- sign: clinic, prescriber, medicines and quantities, never the patient) and rx_dispense_claims (one row per line claimed by a
-- pharmacy). The app role has no direct privilege on either: every read and write goes through the SECURITY DEFINER functions
-- below, which take the caller's tenant from app.tenant_id (never from an argument) and decide region, revocation, validity and
-- remaining quantity inside one row-locked statement, so a double dispense is impossible whatever the callers do concurrently.
CREATE TABLE rx_network_manifests (
  rx_id              uuid PRIMARY KEY,
  issuer_tenant_id   uuid NOT NULL REFERENCES tenants (id),
  issuer_region      text NOT NULL,
  issuer_clinic_name text NOT NULL,
  prescriber_name    text,
  prescriber_reg_no  text,
  signed_at          timestamptz NOT NULL,
  valid_until        timestamptz,
  revoked_at         timestamptz,
  lines              jsonb NOT NULL,
  published_at       timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_rx_network_manifests_issuer ON rx_network_manifests (issuer_tenant_id, signed_at);

CREATE TABLE rx_dispense_claims (
  id                    uuid PRIMARY KEY DEFAULT uuid_v7(),
  rx_id                 uuid NOT NULL REFERENCES rx_network_manifests (rx_id),
  issuer_tenant_id      uuid NOT NULL REFERENCES tenants (id),
  claimant_tenant_id    uuid NOT NULL REFERENCES tenants (id),
  claimant_display_name text NOT NULL,
  line_ref              text NOT NULL,
  qty                   numeric(12,3) NOT NULL CHECK (qty > 0),
  idempotency_key       text NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 200),
  claimed_at            timestamptz NOT NULL DEFAULT now(),
  UNIQUE (claimant_tenant_id, idempotency_key, line_ref)
);
CREATE INDEX idx_rx_dispense_claims_rx ON rx_dispense_claims (rx_id, line_ref);
CREATE INDEX idx_rx_dispense_claims_issuer ON rx_dispense_claims (issuer_tenant_id, claimed_at);

DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    REVOKE ALL ON rx_network_manifests, rx_dispense_claims FROM nabd_app;
  END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_definer') THEN
    GRANT SELECT, INSERT, UPDATE ON rx_network_manifests, rx_dispense_claims TO nabd_definer;
    GRANT SELECT, INSERT ON outbox_events TO nabd_definer;
    GRANT SELECT ON tenants TO nabd_definer;
  END IF;
END $$;

-- The issuing clinic publishes the Rx at sign. The issuer, its region and clinic name are the caller's tenant row; a second publish of the same Rx changes nothing.
CREATE FUNCTION exchange_rx_publish(p_rx uuid, p_prescriber text, p_reg text,
                                    p_signed timestamptz, p_valid timestamptz, p_lines jsonb) RETURNS void
  LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE
  v_t uuid := NULLIF(current_setting('app.tenant_id', true), '')::uuid;
  v_owner uuid;
BEGIN
  IF v_t IS NULL THEN RAISE EXCEPTION 'no tenant bound' USING ERRCODE = '42501'; END IF;
  INSERT INTO rx_network_manifests (rx_id, issuer_tenant_id, issuer_region, issuer_clinic_name, prescriber_name, prescriber_reg_no,
                                    signed_at, valid_until, lines)
  SELECT p_rx, t.id, t.region_code, t.name, p_prescriber, p_reg, p_signed, p_valid, p_lines FROM tenants t WHERE t.id = v_t
  ON CONFLICT (rx_id) DO NOTHING;
  SELECT issuer_tenant_id INTO v_owner FROM rx_network_manifests WHERE rx_id = p_rx;
  IF v_owner <> v_t THEN RAISE EXCEPTION 'prescription belongs to another tenant' USING ERRCODE = '42501'; END IF;
END $$;

-- Only the issuer can withdraw its own Rx.
CREATE FUNCTION exchange_rx_revoke(p_rx uuid) RETURNS void
  LANGUAGE sql SECURITY DEFINER SET search_path = public AS $$
  UPDATE rx_network_manifests SET revoked_at = COALESCE(revoked_at, now())
   WHERE rx_id = p_rx AND issuer_tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid
$$;

-- What a pharmacy tenant may see of a network Rx: nothing at all across regions (only the issuer's region), otherwise the manifest
-- with what is still to give per line. One row; no row when the Rx was never published or belongs to the caller.
CREATE FUNCTION exchange_rx_lookup(p_rx uuid)
  RETURNS TABLE (issuer_tenant_id uuid, issuer_region text, issuer_clinic_name text, prescriber_name text, prescriber_reg_no text,
                 signed_at timestamptz, valid_until timestamptz, revoked_at timestamptz, lines jsonb, last_claim_at timestamptz,
                 last_claimant text)
  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT m.issuer_tenant_id, m.issuer_region, m.issuer_clinic_name,
         CASE WHEN m.issuer_region = (SELECT region_code FROM tenants WHERE id = NULLIF(current_setting('app.tenant_id', true), '')::uuid) THEN m.prescriber_name END,
         CASE WHEN m.issuer_region = (SELECT region_code FROM tenants WHERE id = NULLIF(current_setting('app.tenant_id', true), '')::uuid) THEN m.prescriber_reg_no END,
         m.signed_at, m.valid_until, m.revoked_at,
         CASE WHEN m.issuer_region = (SELECT region_code FROM tenants WHERE id = NULLIF(current_setting('app.tenant_id', true), '')::uuid) THEN
           (SELECT COALESCE(jsonb_agg(jsonb_build_object('lineRef', l->>'lineRef', 'drug', l->>'drug', 'sig', l->>'sig',
                    'qty', (l->>'qty')::numeric,
                    'remaining', (l->>'qty')::numeric - COALESCE((SELECT sum(c.qty) FROM rx_dispense_claims c
                                  WHERE c.rx_id = m.rx_id AND c.line_ref = l->>'lineRef'), 0))), '[]'::jsonb)
              FROM jsonb_array_elements(m.lines) l) END,
         (SELECT max(c.claimed_at) FROM rx_dispense_claims c WHERE c.rx_id = m.rx_id),
         (SELECT c.claimant_display_name FROM rx_dispense_claims c WHERE c.rx_id = m.rx_id ORDER BY c.claimed_at DESC LIMIT 1)
    FROM rx_network_manifests m
   WHERE m.rx_id = p_rx AND m.issuer_tenant_id <> NULLIF(current_setting('app.tenant_id', true), '')::uuid
$$;

-- The atomic claim. Returns {result, remaining:[{lineRef, remaining}]}; result is one of ok, replay, not_found, own_tenant, cross_region,
-- revoked, expired, already_dispensed, exceeds_remaining, unknown_line. The manifest row lock serialises every claim of one Rx, so two
-- pharmacies (or one pharmacy twice) can never take more than the prescribed allowance. A retry with the same key replays the first
-- answer and writes nothing. On ok an event reaches the ISSUER's outbox (ids and the pharmacy's display name only) so its record is audited.
CREATE FUNCTION exchange_rx_claim(p_rx uuid, p_key text, p_lines jsonb) RETURNS jsonb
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
  SELECT EXISTS (SELECT 1 FROM rx_dispense_claims WHERE claimant_tenant_id = v_t AND idempotency_key = p_key) INTO v_replay;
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
            'rxId', p_rx, 'claimantDisplayName', v_name), v_type, 'core/exchange', p_rx);
  END IF;
  SELECT COALESCE(jsonb_agg(jsonb_build_object('lineRef', x->>'lineRef', 'remaining',
           (x->>'qty')::numeric - COALESCE((SELECT sum(c.qty) FROM rx_dispense_claims c WHERE c.rx_id = p_rx AND c.line_ref = x->>'lineRef'), 0))), '[]'::jsonb)
    INTO v_remaining FROM jsonb_array_elements(m.lines) x;
  RETURN jsonb_build_object('result', CASE WHEN v_replay THEN 'replay' ELSE 'ok' END, 'remaining', v_remaining);
END $$;

-- The issuer reads who dispensed its own Rx (the custodian view): clinic names and dates, no patient.
CREATE FUNCTION exchange_rx_claims_for_issuer(p_rx uuid) RETURNS TABLE (claimant_display_name text, claimed_at timestamptz)
  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT claimant_display_name, max(claimed_at) FROM rx_dispense_claims
   WHERE rx_id = p_rx AND issuer_tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid
   GROUP BY claimant_display_name, claimant_tenant_id ORDER BY max(claimed_at)
$$;

REVOKE ALL ON FUNCTION exchange_rx_publish(uuid, text, text, timestamptz, timestamptz, jsonb), exchange_rx_revoke(uuid),
  exchange_rx_lookup(uuid), exchange_rx_claim(uuid, text, jsonb), exchange_rx_claims_for_issuer(uuid) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION exchange_rx_publish(uuid, text, text, timestamptz, timestamptz, jsonb),
      exchange_rx_revoke(uuid), exchange_rx_lookup(uuid), exchange_rx_claim(uuid, text, jsonb),
      exchange_rx_claims_for_issuer(uuid) TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();

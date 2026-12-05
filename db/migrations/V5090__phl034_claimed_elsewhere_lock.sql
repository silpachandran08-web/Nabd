SET lock_timeout = '5s';
-- W14-CS-race: the in-house gate read the other pharmacies' claims with a STABLE sql function (no lock, stale snapshot), so a claim committed
-- between the read and exchange_rx_record_inhouse let the bill and the network both book the full quantity. Same signature, so grants survive.
-- VOLATILE plpgsql: each statement takes a fresh snapshot, so the RETURN QUERY after the lock sees a claim that just committed.
-- Lock order for every caller: prescription_items (id order) -> rx_network_manifests (rx_id order, here) -> claim inserts.
CREATE OR REPLACE FUNCTION exchange_rx_claimed_elsewhere(p_line_refs text[]) RETURNS TABLE (line_ref text, qty numeric)
  LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public AS $$
#variable_conflict use_column
DECLARE v_t uuid := NULLIF(current_setting('app.tenant_id', true), '')::uuid;
BEGIN
  IF v_t IS NULL THEN RAISE EXCEPTION 'no tenant bound' USING ERRCODE = '42501'; END IF;
  PERFORM 1 FROM rx_network_manifests m
   WHERE m.issuer_tenant_id = v_t
     AND EXISTS (SELECT 1 FROM jsonb_array_elements(m.lines) x WHERE x->>'lineRef' = ANY (p_line_refs))
   ORDER BY m.rx_id FOR UPDATE;
  RETURN QUERY SELECT c.line_ref, sum(c.qty) FROM rx_dispense_claims c
   WHERE c.line_ref = ANY (p_line_refs) AND c.issuer_tenant_id = v_t AND c.claimant_tenant_id <> c.issuer_tenant_id GROUP BY c.line_ref;
END $$;
REVOKE ALL ON FUNCTION exchange_rx_claimed_elsewhere(text[]) FROM PUBLIC;
SELECT nabd_adopt_definer_functions();

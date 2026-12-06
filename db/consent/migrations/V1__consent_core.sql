SET lock_timeout = '5s';
-- IDC-040 (ADR-08, doc 07 s3.5): the consent plane. Runs as nabd_consent_owner (infra/db/bootstrap-consent-roles.sql) against its own history
-- table consent.flyway_schema_history; db/consent/migrations is not scanned by the tenant migrator. The runtime role nabd_exchange can only
-- SELECT here (default privileges below) and change state through the SECURITY DEFINER functions of V2; nabd_app and nabd_reports hold nothing.
-- The artefact is the durable record of one cross-facility disclosure: requesting and providing facility are plain uuids (no foreign key into
-- the tenant plane, by design), and a Person is only a uuid (identity plane). The body is what the patient and the doctor approve and what is
-- signed on activation; consent_events and access_log are append-only and hash-chained per artefact (the audit_log design of V14).
CREATE SCHEMA IF NOT EXISTS consent AUTHORIZATION nabd_consent_owner;

REVOKE ALL ON SCHEMA consent FROM PUBLIC;
GRANT USAGE ON SCHEMA consent TO nabd_exchange;

ALTER DEFAULT PRIVILEGES FOR ROLE nabd_consent_owner IN SCHEMA consent GRANT SELECT ON TABLES TO nabd_exchange;
-- functions are service-only: no implicit EXECUTE for PUBLIC; each transition function is granted to nabd_exchange explicitly
ALTER DEFAULT PRIVILEGES FOR ROLE nabd_consent_owner REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE nabd_consent_owner IN SCHEMA consent REVOKE ALL ON TABLES FROM nabd_app, nabd_reports;

CREATE TABLE consent.public_ref_counters (
  region     text NOT NULL CHECK (region ~ '^[A-Z]{2,3}$'),
  year       int  NOT NULL,
  last_value int  NOT NULL DEFAULT 0,
  PRIMARY KEY (region, year)
);

CREATE TABLE consent.consent_artefacts (
  id                   uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  public_ref           text NOT NULL UNIQUE CHECK (public_ref ~ '^C-[A-Z]{2,3}-[0-9]{4}-[0-9]{6,}$'),
  region               text NOT NULL CHECK (region ~ '^[A-Z]{2,3}$'),
  person_id            uuid NOT NULL,
  requesting_tenant_id uuid NOT NULL,
  providing_tenant_id  uuid NOT NULL,
  purpose_code         text NOT NULL CHECK (purpose_code ~ '^[a-z0-9_.-]{1,64}$'),
  categories           text[] NOT NULL CHECK (cardinality(categories) >= 1),
  status               text NOT NULL DEFAULT 'REQUESTED'
                       CHECK (status IN ('REQUESTED', 'PATIENT_APPROVED', 'DOCTOR_APPROVED', 'ACTIVE', 'EXPIRED', 'REVOKED', 'DENIED', 'CANCELLED')),
  break_glass          boolean NOT NULL DEFAULT false,
  review_due_at        timestamptz,
  storage_mode         text NOT NULL DEFAULT 'VIEW' CHECK (storage_mode IN ('VIEW', 'STORE')),
  data_erase_at        timestamptz,
  max_access_count     int CHECK (max_access_count IS NULL OR max_access_count > 0),
  access_count         int NOT NULL DEFAULT 0 CHECK (access_count >= 0),
  body                 jsonb NOT NULL,
  body_hash            text NOT NULL CHECK (body_hash ~ '^[0-9a-f]{64}$'),
  signature_jws        text,
  signing_kid          text,
  requested_by         uuid,
  valid_until          timestamptz NOT NULL,
  created_at           timestamptz NOT NULL,
  updated_at           timestamptz NOT NULL,
  activated_at         timestamptz,
  closed_at            timestamptz,
  CONSTRAINT consent_artefacts_validity_cap CHECK (valid_until > created_at AND valid_until <= created_at + interval '180 days'),
  CONSTRAINT consent_artefacts_btg_review CHECK (NOT break_glass OR review_due_at IS NOT NULL),
  CONSTRAINT consent_artefacts_active_signed CHECK (status <> 'ACTIVE' OR (signature_jws IS NOT NULL AND signing_kid IS NOT NULL)),
  CONSTRAINT consent_artefacts_store_erase CHECK (storage_mode <> 'STORE' OR data_erase_at IS NOT NULL),
  CONSTRAINT consent_artefacts_access_cap CHECK (max_access_count IS NULL OR access_count <= max_access_count)
);
CREATE INDEX idx_consent_artefacts_requesting ON consent.consent_artefacts (requesting_tenant_id, status, created_at DESC);
CREATE INDEX idx_consent_artefacts_providing ON consent.consent_artefacts (providing_tenant_id, status, created_at DESC);
CREATE INDEX idx_consent_artefacts_person ON consent.consent_artefacts (person_id);

CREATE TABLE consent.consent_approvals (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  artefact_id        uuid NOT NULL REFERENCES consent.consent_artefacts(id),
  capacity           text NOT NULL CHECK (capacity IN ('PATIENT', 'DOCTOR')),
  decision           text NOT NULL CHECK (decision IN ('APPROVED', 'DENIED')),
  channel            text NOT NULL CHECK (channel ~ '^[A-Z][A-Z_]{1,19}$'),
  approver_ref       uuid NOT NULL,
  approved_body_hash text NOT NULL CHECK (approved_body_hash ~ '^[0-9a-f]{64}$'),
  approved_categories text[] NOT NULL,
  decided_at         timestamptz NOT NULL,
  UNIQUE (artefact_id, capacity)
);
CREATE INDEX idx_consent_approvals_approver ON consent.consent_approvals (approver_ref);

CREATE TABLE consent.consent_events (
  artefact_id uuid NOT NULL REFERENCES consent.consent_artefacts(id),
  seq         bigint NOT NULL,
  event_type  text NOT NULL CHECK (event_type ~ '^[A-Z_]{3,30}$'),
  from_status text,
  to_status   text,
  actor_type  text NOT NULL CHECK (actor_type IN ('staff', 'patient', 'system')),
  actor_ref   uuid,
  detail      jsonb NOT NULL DEFAULT '{}'::jsonb,
  created_at  timestamptz NOT NULL,
  prev_hash   text,
  row_hash    text NOT NULL,
  PRIMARY KEY (artefact_id, seq)
);

CREATE TABLE consent.access_log (
  artefact_id        uuid NOT NULL REFERENCES consent.consent_artefacts(id),
  seq                bigint NOT NULL,
  accessor_tenant_id uuid NOT NULL,
  accessor_ref       uuid,
  detail             jsonb NOT NULL DEFAULT '{}'::jsonb,
  created_at         timestamptz NOT NULL,
  prev_hash          text,
  row_hash           text NOT NULL,
  PRIMARY KEY (artefact_id, seq)
);

-- one formula for both chains, called from the insert triggers and from verify_chain() so they cannot drift apart (the V14 pattern).
-- The time is rendered in UTC with a fixed format: the hash must not depend on a session's TimeZone or DateStyle.
CREATE FUNCTION consent.chain_hash(p_prev text, p_artefact uuid, p_seq bigint, p_a text, p_b text, p_c text, p_d text, p_detail jsonb, p_at timestamptz)
RETURNS text LANGUAGE sql IMMUTABLE AS $$
  SELECT encode(sha256(convert_to(
    coalesce(p_prev, '') || '|' || p_artefact::text || '|' || p_seq::text || '|' || coalesce(p_a, '') || '|' || coalesce(p_b, '') || '|' ||
    coalesce(p_c, '') || '|' || coalesce(p_d, '') || '|' || coalesce(p_detail::text, '') || '|' ||
    to_char(p_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'), 'UTF8')), 'hex')
$$;
GRANT EXECUTE ON FUNCTION consent.chain_hash(text, uuid, bigint, text, text, text, text, jsonb, timestamptz) TO nabd_exchange; -- pure; verify_chain runs as the caller

CREATE FUNCTION consent.consent_events_chain() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE prev_seq bigint; prev text;
BEGIN
  -- the transition functions already hold the artefact row FOR UPDATE; locking the last event too serializes any other writer on this chain
  SELECT seq, row_hash INTO prev_seq, prev FROM consent.consent_events WHERE artefact_id = NEW.artefact_id ORDER BY seq DESC LIMIT 1 FOR UPDATE;
  NEW.seq := coalesce(prev_seq, 0) + 1;
  NEW.prev_hash := prev;
  NEW.row_hash := consent.chain_hash(prev, NEW.artefact_id, NEW.seq, NEW.event_type, coalesce(NEW.from_status, '') || '>' || coalesce(NEW.to_status, ''),
                                     NEW.actor_type, NEW.actor_ref::text, NEW.detail, NEW.created_at);
  RETURN NEW;
END $$;
CREATE TRIGGER trg_consent_events_chain BEFORE INSERT ON consent.consent_events FOR EACH ROW EXECUTE FUNCTION consent.consent_events_chain();

CREATE FUNCTION consent.access_log_chain() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE prev_seq bigint; prev text;
BEGIN
  SELECT seq, row_hash INTO prev_seq, prev FROM consent.access_log WHERE artefact_id = NEW.artefact_id ORDER BY seq DESC LIMIT 1 FOR UPDATE;
  NEW.seq := coalesce(prev_seq, 0) + 1;
  NEW.prev_hash := prev;
  NEW.row_hash := consent.chain_hash(prev, NEW.artefact_id, NEW.seq, 'ACCESS', NEW.accessor_tenant_id::text, NEW.accessor_ref::text, NULL, NEW.detail, NEW.created_at);
  RETURN NEW;
END $$;
CREATE TRIGGER trg_access_log_chain BEFORE INSERT ON consent.access_log FOR EACH ROW EXECUTE FUNCTION consent.access_log_chain();

-- append-only: a trigger and not a REVOKE, so it holds whatever the grants are (the V14 reasoning)
CREATE FUNCTION consent.append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'consent.% is append-only', TG_TABLE_NAME USING ERRCODE = 'CN008';
END $$;
CREATE TRIGGER trg_consent_events_immutable BEFORE UPDATE OR DELETE ON consent.consent_events FOR EACH ROW EXECUTE FUNCTION consent.append_only();
CREATE TRIGGER trg_consent_events_no_truncate BEFORE TRUNCATE ON consent.consent_events FOR EACH STATEMENT EXECUTE FUNCTION consent.append_only();
CREATE TRIGGER trg_access_log_immutable BEFORE UPDATE OR DELETE ON consent.access_log FOR EACH ROW EXECUTE FUNCTION consent.append_only();
CREATE TRIGGER trg_access_log_no_truncate BEFORE TRUNCATE ON consent.access_log FOR EACH STATEMENT EXECUTE FUNCTION consent.append_only();
CREATE TRIGGER trg_consent_approvals_immutable BEFORE UPDATE OR DELETE ON consent.consent_approvals FOR EACH ROW EXECUTE FUNCTION consent.append_only();

-- Recomputes one chain forward; returns 0 when intact, else the first seq whose hash or link is wrong. Runs as the caller (RLS applies).
CREATE FUNCTION consent.verify_chain(p_artefact uuid, p_kind text) RETURNS bigint LANGUAGE plpgsql STABLE AS $$
DECLARE r record; prev text := NULL; expect text; n bigint := 0;
BEGIN
  IF p_kind = 'events' THEN
    FOR r IN SELECT * FROM consent.consent_events WHERE artefact_id = p_artefact ORDER BY seq LOOP
      n := n + 1;
      expect := consent.chain_hash(prev, r.artefact_id, r.seq, r.event_type, coalesce(r.from_status, '') || '>' || coalesce(r.to_status, ''), r.actor_type, r.actor_ref::text, r.detail, r.created_at);
      IF r.seq <> n OR r.prev_hash IS DISTINCT FROM prev OR r.row_hash <> expect THEN RETURN r.seq; END IF;
      prev := r.row_hash;
    END LOOP;
  ELSIF p_kind = 'access' THEN
    FOR r IN SELECT * FROM consent.access_log WHERE artefact_id = p_artefact ORDER BY seq LOOP
      n := n + 1;
      expect := consent.chain_hash(prev, r.artefact_id, r.seq, 'ACCESS', r.accessor_tenant_id::text, r.accessor_ref::text, NULL, r.detail, r.created_at);
      IF r.seq <> n OR r.prev_hash IS DISTINCT FROM prev OR r.row_hash <> expect THEN RETURN r.seq; END IF;
      prev := r.row_hash;
    END LOOP;
  ELSE
    RAISE EXCEPTION 'unknown chain %', p_kind;
  END IF;
  RETURN 0;
END $$;
GRANT EXECUTE ON FUNCTION consent.verify_chain(uuid, text) TO nabd_exchange;

-- Row security: FORCE on every table, so even the owner (whose functions do the writing) is bound by a policy. The service reads only
-- artefacts of the facility named in app.consent_tenant (set per transaction from the caller's token); the owner policy is what the definer
-- functions run under. Nothing here is reachable by another tenant, and nabd_exchange has no write policy at all.
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['public_ref_counters', 'consent_artefacts', 'consent_approvals', 'consent_events', 'access_log'] LOOP
    EXECUTE format('ALTER TABLE consent.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE consent.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY consent_owner ON consent.%I TO nabd_consent_owner USING (true) WITH CHECK (true)', t);
  END LOOP;
  CREATE POLICY party_read ON consent.consent_artefacts FOR SELECT TO nabd_exchange USING (
    requesting_tenant_id = nullif(current_setting('app.consent_tenant', true), '')::uuid
    OR providing_tenant_id = nullif(current_setting('app.consent_tenant', true), '')::uuid);
  FOREACH t IN ARRAY ARRAY['consent_approvals', 'consent_events', 'access_log'] LOOP
    -- a child row is visible exactly when its artefact is (the subquery runs under the artefact's own policy)
    EXECUTE format('CREATE POLICY party_read ON consent.%I FOR SELECT TO nabd_exchange USING (EXISTS (SELECT 1 FROM consent.consent_artefacts a WHERE a.id = artefact_id))', t);
  END LOOP;
END $$;

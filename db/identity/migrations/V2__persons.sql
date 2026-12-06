SET lock_timeout = '5s';
-- IDC-033 (ADR-08, doc 07 s3.5): the Person graph. Runs as nabd_identity_owner against identity.flyway_schema_history.
-- One database per region, and every row also carries its region and every query filters on it. Identifiers are never stored in
-- clear: values are AES-GCM sealed and looked up through a keyed blind index (HMAC with the regional link key). A mobile number
-- identifies a login account and never merges two Persons; one account manages several Persons (self + dependants).
-- tenant_id and patient_id are plain uuids: the tenant plane's tables are unreachable from this schema (no foreign key, by design).
CREATE TABLE identity.login_accounts (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  region             text NOT NULL CHECK (region ~ '^[A-Z]{2}$'),
  mobile_blind_index text NOT NULL CHECK (mobile_blind_index ~ '^[0-9a-f]{64}$'),
  mobile_enc         bytea NOT NULL,
  created_at         timestamptz NOT NULL DEFAULT now(),
  UNIQUE (region, mobile_blind_index)
);

CREATE TABLE identity.persons (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  region         text NOT NULL CHECK (region ~ '^[A-Z]{2}$'),
  assurance      text NOT NULL DEFAULT 'L1' CHECK (assurance IN ('L1', 'L2')),
  name_enc       bytea NOT NULL,
  dob_blind_index text CHECK (dob_blind_index ~ '^[0-9a-f]{64}$'),
  created_at     timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE identity.login_account_persons (
  login_account_id uuid NOT NULL REFERENCES identity.login_accounts(id),
  person_id        uuid NOT NULL REFERENCES identity.persons(id),
  relation         text NOT NULL CHECK (relation IN ('self', 'dependant')),
  created_at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (login_account_id, person_id)
);
CREATE INDEX idx_login_account_persons_person ON identity.login_account_persons (person_id);

CREATE TABLE identity.person_identifiers (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  person_id    uuid NOT NULL REFERENCES identity.persons(id),
  region       text NOT NULL CHECK (region ~ '^[A-Z]{2}$'),
  id_type      text NOT NULL CHECK (id_type IN ('ABHA_NUMBER')),
  blind_index  text NOT NULL CHECK (blind_index ~ '^[0-9a-f]{64}$'),
  value_enc    bytea NOT NULL,
  last4        text NOT NULL CHECK (length(last4) BETWEEN 1 AND 4),
  verified_via text NOT NULL CHECK (verified_via IN ('ABDM_OTP')),
  verified_at  timestamptz NOT NULL DEFAULT now(),
  UNIQUE (region, id_type, blind_index)
);
CREATE INDEX idx_person_identifiers_person ON identity.person_identifiers (person_id);

CREATE TABLE identity.person_links (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  person_id     uuid NOT NULL REFERENCES identity.persons(id),
  region        text NOT NULL CHECK (region ~ '^[A-Z]{2}$'),
  tenant_id     uuid NOT NULL,
  patient_id    uuid NOT NULL,
  person_ref    text NOT NULL CHECK (length(person_ref) = 43),
  facility_name text NOT NULL,
  assurance     text NOT NULL CHECK (assurance IN ('L1', 'L2')),
  linked_at     timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, patient_id),
  UNIQUE (person_id, tenant_id),
  UNIQUE (tenant_id, person_ref)
);
CREATE INDEX idx_person_links_person ON identity.person_links (person_id);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['login_accounts', 'persons', 'login_account_persons', 'person_identifiers', 'person_links'] LOOP
    EXECUTE format('ALTER TABLE identity.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE identity.%I FORCE ROW LEVEL SECURITY', t);
    -- the plane is one database per region and only nabd_identity reaches it; every query also filters on region
    EXECUTE format('CREATE POLICY identity_plane ON identity.%I TO nabd_identity USING (true) WITH CHECK (true)', t);
  END LOOP;
END $$;

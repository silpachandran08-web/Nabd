SET lock_timeout = '5s';
-- CLN-012: regional ICD-10 reference lists. No tenant_id, no RLS: a list is regional data shared by every clinic of the cell, owned by
-- the migrator and SELECT-only for nabd_app (changes only through a versioned import). A list with regions = '{}' applies to every
-- region (the WHO fallback); an AM list names the regions it is licensed for and is preferred there. Only a small set of WHO
-- ICD-10 (2019) codes is seeded for tests and demos; the full WHO list and any ICD-10-AM list are loaded by the import job.
CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE TABLE icd10_lists (
  list_version text PRIMARY KEY CHECK (length(btrim(list_version)) BETWEEN 1 AND 64),
  source       text NOT NULL CHECK (source IN ('WHO', 'AM')),
  regions      text[] NOT NULL DEFAULT '{}',
  active       boolean NOT NULL DEFAULT false,
  loaded_at    timestamptz NOT NULL DEFAULT now()
);
-- one active list per source and region set is enforced by the import job; the lookup prefers AM, then WHO

CREATE TABLE icd10_codes (
  list_version text NOT NULL REFERENCES icd10_lists(list_version),
  code         text NOT NULL CHECK (code ~ '^[A-Z][0-9]{2}(\.[0-9A-Z]{1,4})?$'),
  title        text NOT NULL CHECK (length(btrim(title)) BETWEEN 1 AND 300),
  synonyms     text[] NOT NULL DEFAULT '{}',
  chapter      text,
  billable     boolean NOT NULL DEFAULT true,
  search_text  text NOT NULL,
  PRIMARY KEY (list_version, code)
);
-- migration-lint: allow MIG-001 the table is new and empty at creation; CONCURRENTLY cannot run in the Flyway transaction
CREATE INDEX idx_icd10_codes_search ON icd10_codes USING gin (search_text gin_trgm_ops);

INSERT INTO icd10_lists (list_version, source, regions, active) VALUES ('who-icd10-2019-seed', 'WHO', '{}', true);
INSERT INTO icd10_codes (list_version, code, title, chapter, search_text)
SELECT 'who-icd10-2019-seed', v.code, v.title, v.chapter, lower(v.code || ' ' || v.title)
FROM (VALUES
  ('E10',   'Type 1 diabetes mellitus', 'IV'),
  ('E11',   'Type 2 diabetes mellitus', 'IV'),
  ('E11.2', 'Type 2 diabetes mellitus with renal complications', 'IV'),
  ('E11.9', 'Type 2 diabetes mellitus without complications', 'IV'),
  ('I10',   'Essential (primary) hypertension', 'IX'),
  ('J06.9', 'Acute upper respiratory infection, unspecified', 'X'),
  ('J45.9', 'Asthma, unspecified', 'X'),
  ('K21.9', 'Gastro-oesophageal reflux disease without oesophagitis', 'XI')
) AS v(code, title, chapter);

DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON icd10_lists, icd10_codes FROM nabd_app;
    GRANT SELECT ON icd10_lists, icd10_codes TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();

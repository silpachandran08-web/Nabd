SET lock_timeout = '5s';
-- CLN-035: a signed prescription records where its safety checks came from (the Clinical Intelligence service, the local
-- rules, or both across lines) and the rule versions used. Both are written once, in the same UPDATE as the signing
-- (V51 trigger refuses any later UPDATE of a signed row). NULL = drafts and prescriptions signed before this migration
-- ("not recorded", never read as local or remote). NOT VALID: no table scan; every new write is checked.
ALTER TABLE prescriptions ADD COLUMN IF NOT EXISTS cds_source text;
ALTER TABLE prescriptions ADD COLUMN IF NOT EXISTS cds_rule_versions jsonb;
ALTER TABLE prescriptions DROP CONSTRAINT IF EXISTS prescriptions_cds_source_check;
ALTER TABLE prescriptions ADD CONSTRAINT prescriptions_cds_source_check CHECK (cds_source IS NULL OR cds_source IN ('local', 'remote', 'mixed')) NOT VALID;

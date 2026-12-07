SET lock_timeout = '5s';
-- OPS-061: the vaccine reference data is keyed by the tenant's region code (IN, SA, AE) like every other regional table, so code needs no
-- region switch. V4440 used IN/KSA/UAE; rename the markets (none were seeded, but a clinic's own import may exist). The FK is dropped
-- and re-added so parent and child keys change together.
ALTER TABLE vaccine_schedule_definitions DROP CONSTRAINT IF EXISTS vaccine_schedule_definitions_market_version_fkey;
ALTER TABLE vaccine_schedule_versions DROP CONSTRAINT IF EXISTS vaccine_schedule_versions_market_check;
UPDATE vaccine_schedule_versions SET market = 'SA' WHERE market = 'KSA';
UPDATE vaccine_schedule_versions SET market = 'AE' WHERE market = 'UAE';
UPDATE vaccine_schedule_definitions SET market = 'SA' WHERE market = 'KSA';
UPDATE vaccine_schedule_definitions SET market = 'AE' WHERE market = 'UAE';
ALTER TABLE vaccine_schedule_versions ADD CONSTRAINT vaccine_schedule_versions_market_check CHECK (market IN ('IN', 'SA', 'AE')) NOT VALID;
ALTER TABLE vaccine_schedule_versions VALIDATE CONSTRAINT vaccine_schedule_versions_market_check;
ALTER TABLE vaccine_schedule_definitions ADD CONSTRAINT vaccine_schedule_definitions_market_version_fkey
  FOREIGN KEY (market, version) REFERENCES vaccine_schedule_versions (market, version);

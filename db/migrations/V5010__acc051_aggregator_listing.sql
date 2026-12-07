SET lock_timeout = '5s';
-- ACC-051: the clinic's own switch for the Nabd aggregator listing (EP35). Off by default; only the owner changes it (PUT /v1/aggregator/listing).
-- Every change is mirrored to the patient-access Edge by organization.listing.changed.v1 (index + CDN purge, delisting within 5 minutes).
-- Public/operational flags only, no patient data. tenants already has row-level security.
ALTER TABLE tenants ADD COLUMN IF NOT EXISTS aggregator_listed boolean NOT NULL DEFAULT false;
ALTER TABLE tenants ADD COLUMN IF NOT EXISTS aggregator_listed_changed_at timestamptz;

-- ACC-049/051: the aggregator index of this Edge. One row per CLINIC that has opted in (Core: tenants.aggregator_listed, mirrored by
-- organization.listing.changed.v1); a delisted clinic keeps its row with opted_in = false and no doctors (so a late event cannot revive it).
-- profile holds public fields only (clinic name, time zone); lat/lng are the clinic's own published coordinates (null = no distance search).
-- Class F (public) data: no patient data of any kind. The tenant policy lets the clinic's own projector write; the public search reads
-- across clinics only inside a transaction that sets app.aggregator_search = 'on', and then only opted-in rows (policy public_search).
CREATE TABLE aggregator_listings (
    tenant_id    uuid             PRIMARY KEY,
    opted_in     boolean          NOT NULL DEFAULT false,
    published_at timestamptz,
    profile      jsonb            NOT NULL DEFAULT '{}'::jsonb,
    lat          double precision CHECK (lat BETWEEN -90 AND 90),
    lng          double precision CHECK (lng BETWEEN -180 AND 180),
    updated_at   timestamptz      NOT NULL DEFAULT now()
);
ALTER TABLE aggregator_listings ENABLE ROW LEVEL SECURITY;
ALTER TABLE aggregator_listings FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON aggregator_listings
    USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY public_search ON aggregator_listings FOR SELECT
    USING (opted_in AND current_setting('app.aggregator_search', true) = 'on');

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'edge_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON aggregator_listings TO edge_app;
    END IF;
END $$;

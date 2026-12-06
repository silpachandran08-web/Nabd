-- ACC-049: one searchable document per doctor of an opted-in clinic: display name, primary specialty code, spoken languages, the next
-- free slot and a coarse wait band (e.g. '20-30' minutes) from Core's ETA engine. Class F only: nothing here identifies a patient.
-- next_slot is rebuilt within 60 s of a booking (debounced to 30 s per doctor); rows of a delisted clinic are deleted.
CREATE TABLE aggregator_doctors (
    tenant_id    uuid        NOT NULL,
    doctor_id    uuid        NOT NULL,
    display_name text        NOT NULL,
    specialty    text,
    languages    text[]      NOT NULL DEFAULT '{}',
    next_slot    timestamptz,
    wait_band    text        CHECK (wait_band IS NULL OR wait_band ~ '^[0-9]+-[0-9]+$' OR wait_band ~ '^[0-9]+\+$'),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, doctor_id)
);
CREATE INDEX aggregator_doctors_specialty ON aggregator_doctors (specialty, next_slot);
ALTER TABLE aggregator_doctors ENABLE ROW LEVEL SECURITY;
ALTER TABLE aggregator_doctors FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON aggregator_doctors
    USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY public_search ON aggregator_doctors FOR SELECT
    USING (current_setting('app.aggregator_search', true) = 'on'
           AND EXISTS (SELECT 1 FROM aggregator_listings l WHERE l.tenant_id = aggregator_doctors.tenant_id AND l.opted_in));

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'edge_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON aggregator_doctors TO edge_app;
    END IF;
END $$;

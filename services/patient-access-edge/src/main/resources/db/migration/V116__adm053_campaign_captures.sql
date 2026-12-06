-- ADM-053: the campaign tag ("CMP-IG-Oct") from a first chat message, kept until the patient's next booking is made, then forgotten. contact_hash is the
-- Edge's opaque phone key (as in referral_captures); the tag is the clinic's own label, not PHI. One tag per chat, 7 days; a newer link replaces it.
CREATE TABLE campaign_captures (
    tenant_id    uuid        NOT NULL,
    contact_hash text        NOT NULL,
    tag          text        NOT NULL CHECK (tag ~ '^[A-Za-z0-9][A-Za-z0-9-]{1,23}$'),
    expires_at   timestamptz NOT NULL DEFAULT now() + interval '7 days',
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, contact_hash)
);
ALTER TABLE campaign_captures ENABLE ROW LEVEL SECURITY;
ALTER TABLE campaign_captures FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON campaign_captures
    USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'edge_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON campaign_captures TO edge_app;
    END IF;
END $$;

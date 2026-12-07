-- COM-059: the friend's referral code ("REF-ABC1234") from a first chat message, kept until the new patient's registration finishes and Core records the
-- attribution. contact_hash is the Edge's opaque phone key (as in contact_languages); the code is a random token, not PHI. One code per chat, 7 days.
CREATE TABLE referral_captures (
    tenant_id    uuid        NOT NULL,
    contact_hash text        NOT NULL,
    code         text        NOT NULL CHECK (code ~ '^[A-Z0-9]{6,12}$'),
    expires_at   timestamptz NOT NULL DEFAULT now() + interval '7 days',
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, contact_hash)
);
ALTER TABLE referral_captures ENABLE ROW LEVEL SECURITY;
ALTER TABLE referral_captures FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON referral_captures
    USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'edge_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON referral_captures TO edge_app;
    END IF;
END $$;

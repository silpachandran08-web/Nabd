-- ACC-047: one-time codes and the short page session behind the branded booking page / widget.
-- Hashes only: the phone is its sha-256 (the household key Core uses), the code and the session token are sha-256 too. No raw phone, no PHI.
-- A verified row doubles as the server-side session (httpOnly cookie carries the random token; only its hash is stored).
CREATE TABLE otp_challenges (
    id                 uuid        PRIMARY KEY,
    tenant_id          uuid        NOT NULL,
    phone_hash         text        NOT NULL,
    code_hash          text        NOT NULL,
    expires_at         timestamptz NOT NULL,
    attempts           integer     NOT NULL DEFAULT 0,
    verified_at        timestamptz,
    session_hash       text,
    session_expires_at timestamptz,
    created_at         timestamptz NOT NULL DEFAULT now()
);
-- migration-lint: allow MIG-001 table created in this same migration
CREATE INDEX otp_challenges_session_idx ON otp_challenges (session_hash) WHERE session_hash IS NOT NULL;

ALTER TABLE otp_challenges ENABLE ROW LEVEL SECURITY;
ALTER TABLE otp_challenges FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON otp_challenges
    USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'edge_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON otp_challenges TO edge_app;
    END IF;
END $$;

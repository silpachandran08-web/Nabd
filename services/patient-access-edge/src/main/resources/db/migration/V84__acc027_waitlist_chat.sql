-- ACC-027: the chat waitlist entries of this Edge. waitlist_ref is Core's waitlist entry id; contact_hash and patient_ref are the Edge's own
-- opaque keys, so a freed-slot offer can be sent back to the right chat. slot_start/expires_at describe the live offer (null until Core
-- offers one). No name, no reason, no text.
CREATE TABLE waitlist_chat_entries (
    tenant_id    uuid        NOT NULL,
    waitlist_ref text        NOT NULL,
    contact_hash text        NOT NULL,
    patient_ref  text        NOT NULL,
    slot_start   timestamptz,
    expires_at   timestamptz,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, waitlist_ref)
);
ALTER TABLE waitlist_chat_entries ENABLE ROW LEVEL SECURITY;
ALTER TABLE waitlist_chat_entries FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON waitlist_chat_entries
    USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'edge_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON waitlist_chat_entries TO edge_app;
    END IF;
END $$;

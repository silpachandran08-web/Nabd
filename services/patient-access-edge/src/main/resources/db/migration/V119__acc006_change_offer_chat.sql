-- ACC-006: the change offers (staff moved or blocked a booking) this Edge sent to a chat. offer_ref is Core's offer id; contact_hash is the Edge's own
-- opaque key, so only that chat can take the offer. slots holds the times still on offer (ISO-8601, no name, no reason, no text).
CREATE TABLE change_offer_chat (
    tenant_id    uuid        NOT NULL,
    offer_ref    text        NOT NULL,
    contact_hash text        NOT NULL,
    slots        text        NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, offer_ref)
);
ALTER TABLE change_offer_chat ENABLE ROW LEVEL SECURITY;
ALTER TABLE change_offer_chat FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON change_offer_chat
    USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'edge_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON change_offer_chat TO edge_app;
    END IF;
END $$;

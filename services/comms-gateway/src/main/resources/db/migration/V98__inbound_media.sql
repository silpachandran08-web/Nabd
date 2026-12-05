SET lock_timeout = '5s';
-- COM-033: one row per voice note / photo / document a patient sent. The bytes live in encrypted object storage under object_key
-- (never in this table); scan_status says whether they may be shown. Referenced by inbound_messages.media_ref (V12).
-- The spec names this V22; V98 is this unit's Comms number. attached_* make "Attach to visit" idempotent per message.
CREATE TABLE inbound_media (
  id                    uuid PRIMARY KEY,
  tenant_id             uuid NOT NULL,
  inbound_message_id    uuid NOT NULL REFERENCES inbound_messages (id),
  meta_media_id         text NOT NULL,
  mime                  text NOT NULL,
  size_bytes            bigint CHECK (size_bytes IS NULL OR size_bytes >= 0),
  object_key            text,
  scan_status           text NOT NULL DEFAULT 'pending' CHECK (scan_status IN ('pending','clean','infected','failed')),
  failure_reason        text CHECK (failure_reason IS NULL OR failure_reason IN ('MEDIA_EXPIRED','UNSUPPORTED_TYPE','TOO_LARGE','TYPE_MISMATCH','DOWNLOAD_FAILED')),
  downloaded_at         timestamptz,
  attached_encounter_id uuid,
  attached_document_id  uuid,
  attached_at           timestamptz,
  created_at            timestamptz NOT NULL DEFAULT now(),
  UNIQUE (inbound_message_id)
);
ALTER TABLE inbound_media ENABLE ROW LEVEL SECURITY;
ALTER TABLE inbound_media FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON inbound_media
  USING (tenant_id = current_setting('app.tenant_id', true)::uuid)
  WITH CHECK (tenant_id = current_setting('app.tenant_id', true)::uuid);

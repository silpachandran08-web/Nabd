SET lock_timeout = '5s';
-- COM-047: a card photo the patient attaches in the pre-visit WhatsApp Flow is not a chat message: the Edge downloads and decrypts it
-- (Meta's Flow media encryption) and hands the plain bytes over, and the same scan and encrypted storage as COM-033 apply. Such a row
-- has no inbound message and no Meta media id; source says which kind it is. Existing rows are all 'message'.
ALTER TABLE inbound_media
  ALTER COLUMN inbound_message_id DROP NOT NULL,
  ALTER COLUMN meta_media_id DROP NOT NULL,
  ADD COLUMN source text NOT NULL DEFAULT 'message';
ALTER TABLE inbound_media ADD CONSTRAINT inbound_media_source CHECK (source IN ('message', 'flow')) NOT VALID;
ALTER TABLE inbound_media ADD CONSTRAINT inbound_media_origin CHECK (source = 'flow' OR (inbound_message_id IS NOT NULL AND meta_media_id IS NOT NULL)) NOT VALID;

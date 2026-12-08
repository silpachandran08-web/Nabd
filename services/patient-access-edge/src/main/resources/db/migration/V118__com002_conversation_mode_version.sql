-- COM-002/COM-030: the version (Comms' clock millis) of the last staff takeover / hand-back applied to a conversation, so a stale redelivered
-- mode_changed event cannot undo a newer one. 0 = none yet. Additive, default-filled; not a context key (handlers rebuild the context).
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS mode_version bigint NOT NULL DEFAULT 0;

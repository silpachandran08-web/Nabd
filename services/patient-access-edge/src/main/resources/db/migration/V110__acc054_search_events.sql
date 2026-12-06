SET lock_timeout = '5s';
-- ACC-054: one row per public aggregator search. Class F, no identity of any kind: the specialty stem (never the free text), the requested
-- language, a geohash-5 cell (about 5 km; only when the caller sent a position, the position itself is never stored), the number of results and
-- the channel. No tenant, no IP, no phone. Retention is 400 days (swept by DemandRollup).
-- shortcut: one plain table, not daily partitions; the sweep deletes by 'at'. Upgrade to partitions if volume passes a few million rows a day.
CREATE TABLE IF NOT EXISTS search_events (
    id        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    at        timestamptz NOT NULL DEFAULT now(),
    specialty text CHECK (specialty IS NULL OR length(specialty) <= 40),
    lang      text CHECK (lang IS NULL OR lang ~ '^[a-z]{2,3}$'),
    geohash5  text CHECK (geohash5 IS NULL OR geohash5 ~ '^[0-9b-hjkmnp-z]{5}$'),
    results   integer NOT NULL CHECK (results >= 0),
    channel   text NOT NULL DEFAULT 'web' CHECK (channel IN ('web', 'whatsapp'))
);
CREATE INDEX IF NOT EXISTS search_events_at ON search_events (at);

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'edge_app') THEN
        GRANT SELECT, INSERT, DELETE ON search_events TO edge_app;
    END IF;
END $$;

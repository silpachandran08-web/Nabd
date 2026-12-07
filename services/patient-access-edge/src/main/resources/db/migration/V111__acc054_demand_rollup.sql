SET lock_timeout = '5s';
-- ACC-054: the daily demand-vs-coverage rollup, one row per (clinic-zone day, geohash-5 area, specialty stem). Counts only; rebuilt per day by
-- DemandRollup. area 'none' = searches that sent no position; specialty 'any' = searches with no mapped specialty. listed_clinics is the
-- number of opted-in clinics with a doctor of that specialty in that area when the rollup ran.
CREATE TABLE IF NOT EXISTS demand_rollup (
    day            date    NOT NULL,
    area           text    NOT NULL CHECK (area ~ '^([0-9b-hjkmnp-z]{5}|none)$'),
    specialty      text    NOT NULL CHECK (length(specialty) <= 40),
    searches       integer NOT NULL CHECK (searches >= 0),
    unmatched      integer NOT NULL CHECK (unmatched >= 0 AND unmatched <= searches),
    listed_clinics integer NOT NULL CHECK (listed_clinics >= 0),
    PRIMARY KEY (day, area, specialty)
);

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'edge_app') THEN
        GRANT SELECT, INSERT, DELETE ON demand_rollup TO edge_app;
    END IF;
END $$;

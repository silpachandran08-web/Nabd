SET lock_timeout = '5s';
-- ADM-004 AC4: a trial that ends unconverted stays readable and exportable until this moment (expiry + 30 days). NULL = no window
-- (an active clinic, or one that lapsed after converting: those keep read access with no end and are never locked or deleted).
ALTER TABLE tenants ADD COLUMN IF NOT EXISTS export_until timestamptz;

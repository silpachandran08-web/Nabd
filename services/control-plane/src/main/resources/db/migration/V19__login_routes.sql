-- PLT-063: the global login router's table. An identifier (staff email or mobile) is stored only as an HMAC-SHA256 keyed with the
-- region's pepper, next to the region and cell that hold the account. No name, phone number or email is ever written here.
SET lock_timeout = '5s';

CREATE TABLE login_routes (
  identifier_hmac bytea       PRIMARY KEY,
  region          text        NOT NULL CHECK (region ~ '^[A-Z]{2}$'),
  cell            text        NOT NULL,
  updated_at      timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT login_routes_hmac_len CHECK (octet_length(identifier_hmac) = 32)
);

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'control_app') THEN
        GRANT SELECT, INSERT, UPDATE ON login_routes TO control_app;
    END IF;
END $$;

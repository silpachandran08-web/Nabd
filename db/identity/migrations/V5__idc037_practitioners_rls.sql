SET lock_timeout = '5s';
-- IDC-037 follow-up: V4 created the practitioner tables without row-level security. Same plane policy as V2: one database per region, only
-- nabd_identity reaches it, every query filters on region. Forced so the owner is bound too.
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['practitioners', 'practitioner_registrations'] LOOP
    EXECUTE format('ALTER TABLE identity.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE identity.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY identity_plane ON identity.%I TO nabd_identity USING (true) WITH CHECK (true)', t);
  END LOOP;
END $$;

SET lock_timeout = '5s';
-- PHL-049: the QR on a lab report PDF opens a public verify page (no session). This returns the clinic that owns a verify code
-- (nothing else) so the caller can bind it before reading the report under RLS (same pattern as report_delivery_link_tenant, V3970).
CREATE FUNCTION lab_report_verify_tenant(p_code text) RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public
AS $$ SELECT tenant_id FROM lab_reports WHERE verify_code = p_code $$;
REVOKE ALL ON FUNCTION lab_report_verify_tenant(text) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION lab_report_verify_tenant(text) TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();

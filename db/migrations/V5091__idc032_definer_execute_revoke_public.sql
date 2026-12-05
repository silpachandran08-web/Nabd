SET lock_timeout = '5s';
-- IDC-032 S1: these SECURITY DEFINER functions kept the default EXECUTE for PUBLIC, so the identity runtime role (which has no RLS tenant
-- binding of its own) could call tenant-plane entry points. Callable functions go to the app roles only; trigger functions need no grant
-- (a trigger does not check EXECUTE when it fires).
REVOKE EXECUTE ON FUNCTION abdm_tenant_for_hfr(text), audit_log_chain(), billing_clinic_tax_profile(),
  owner_set_branch_billing(uuid, uuid, text, text, text), tenants_data_gate_guard() FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
  FOREACH r IN ARRAY ARRAY['nabd_app', 'nabd_reports'] LOOP
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
      EXECUTE format('GRANT EXECUTE ON FUNCTION abdm_tenant_for_hfr(text), billing_clinic_tax_profile(), owner_set_branch_billing(uuid, uuid, text, text, text) TO %I', r);
    END IF;
  END LOOP;
END $$;

SET lock_timeout = '5s';
-- PLT-059: a module the plan no longer includes keeps its history readable, and the owner may export it for 90 days. One row
-- per clinic and module, written when a downgrade moves the subscription (OwnerPlanService, in the clinic's tenant transaction)
-- and removed when the module comes back. Nothing here deletes clinical or financial rows: it only records since when the
-- module has been read-only and until when the export window is open. master schema, forced tenant RLS like
-- master.subscription_changes (V3061); no PHI.
CREATE TABLE master.tenant_module_readonly (
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  module_code  text NOT NULL,
  read_only_at timestamptz NOT NULL DEFAULT now(),
  export_until timestamptz NOT NULL,
  PRIMARY KEY (tenant_id, module_code)
);
-- nabd_app has no DELETE on the master schema (V210); regaining a module deletes its row, so this one table gets it (precedent V3590).
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT DELETE ON master.tenant_module_readonly TO nabd_app;
  END IF;
END $$;
SELECT enforce_tenant_rls('master.tenant_module_readonly');
SELECT nabd_adopt_definer_functions();

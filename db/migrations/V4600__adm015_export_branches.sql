SET lock_timeout = '5s';
-- ADM-015: an export can cover several branches. Branches are separate clinics of one brand; the brand's owner lists the ones to
-- include (validated against brand_login_branches at start). The worker reads each branch under that branch's own tenant scope.
-- NULL = this clinic only. RLS on data_export_jobs is unchanged (V3001 enforce_tenant_rls).
ALTER TABLE data_export_jobs ADD COLUMN IF NOT EXISTS branch_ids uuid[];

SET lock_timeout = '5s';
-- ADM-003: a self-serve trial runs the same provisioning job as an operator-made one. Expand only: every existing job reads
-- origin = 'operator'. A trial job has no operator and no source clinic, so the requester check also accepts a job tied to a
-- verified trial sign-up. seed_demo loads the synthetic demo clinic (patients flagged is_synthetic, doctors, today's queue).
ALTER TABLE master.provisioning_jobs ADD COLUMN IF NOT EXISTS origin text NOT NULL DEFAULT 'operator';
ALTER TABLE master.provisioning_jobs ADD CONSTRAINT provisioning_jobs_origin_check
  CHECK (origin IN ('operator', 'self_serve', 'white_glove')) NOT VALID;
ALTER TABLE master.provisioning_jobs VALIDATE CONSTRAINT provisioning_jobs_origin_check;
ALTER TABLE master.provisioning_jobs ADD COLUMN IF NOT EXISTS plan_code text;
ALTER TABLE master.provisioning_jobs ADD COLUMN IF NOT EXISTS demo_specialty text;
ALTER TABLE master.provisioning_jobs ADD COLUMN IF NOT EXISTS trial_signup_id uuid REFERENCES master.trial_signups(id);

ALTER TABLE master.provisioning_jobs DROP CONSTRAINT IF EXISTS provisioning_jobs_requester_check;
ALTER TABLE master.provisioning_jobs ADD CONSTRAINT provisioning_jobs_requester_check
  CHECK (requested_by IS NOT NULL OR (requested_by_staff IS NOT NULL AND source_tenant_id IS NOT NULL)
         OR (origin = 'self_serve' AND trial_signup_id IS NOT NULL)) NOT VALID;
ALTER TABLE master.provisioning_jobs VALIDATE CONSTRAINT provisioning_jobs_requester_check;

ALTER TABLE master.provisioning_job_steps DROP CONSTRAINT IF EXISTS provisioning_job_steps_step_name_check;
ALTER TABLE master.provisioning_job_steps ADD CONSTRAINT provisioning_job_steps_step_name_check CHECK (step_name IN (
  'create_tenant', 'migrate_schema', 'seed_masters', 'provision_whatsapp', 'verify_invite_owner', 'go_live', 'copy_config', 'seed_demo'
)) NOT VALID;
ALTER TABLE master.provisioning_job_steps VALIDATE CONSTRAINT provisioning_job_steps_step_name_check;

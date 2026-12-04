SET lock_timeout = '5s';
-- PLT-012: the break_glass step-up token is single use. Its jti is stored on the grant it opened; a replay finds it and is refused.
ALTER TABLE break_glass_grants ADD COLUMN step_up_jti uuid;

-- migration-lint: allow MIG-001 break_glass_grants holds a handful of rows per clinic; CONCURRENTLY cannot run in the Flyway transaction
CREATE UNIQUE INDEX uq_break_glass_step_up_jti ON break_glass_grants (step_up_jti) WHERE step_up_jti IS NOT NULL;

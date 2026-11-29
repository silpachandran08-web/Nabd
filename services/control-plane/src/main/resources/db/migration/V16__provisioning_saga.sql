-- PLT-062: the Control Plane's provisioning saga. State lives on the job (saga_state), the reserved slugs and the two-operator
-- lifecycle requests get their own tables. No PHI: ids, slugs, operator ids and status words only.
SET lock_timeout = '5s';

ALTER TABLE master.provisioning_jobs
  ADD COLUMN cell text,
  ADD COLUMN saga_state jsonb,
  ADD COLUMN approvals jsonb;

-- A slug is reserved here before any cell is asked to create the clinic, so two operators cannot race for it across cells.
CREATE TABLE master.slug_reservations (
  slug       citext PRIMARY KEY,
  tenant_id  uuid NOT NULL,
  job_id     uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);

-- Suspend / offboard: one operator asks, a different operator approves, then the cell is called (PLT-062 AC4).
CREATE TABLE master.tenant_lifecycle_requests (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id    uuid NOT NULL,
  cell         text NOT NULL,
  to_status    text NOT NULL,
  reason       text NOT NULL,
  requested_by text NOT NULL,
  approved_by  text,
  status       text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'executed', 'rejected')),
  result_code  text,
  created_at   timestamptz NOT NULL DEFAULT now(),
  decided_at   timestamptz
);
CREATE INDEX tenant_lifecycle_requests_tenant_idx ON master.tenant_lifecycle_requests (tenant_id, created_at DESC);

-- AC5: once a clinic's region and cell are known they never change (data residency). Setting them the first time, or
-- re-applying the same values (a redelivered event), stays allowed.
CREATE FUNCTION tenant_directory_region_pin() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF (OLD.region_code IS NOT NULL AND NEW.region_code IS DISTINCT FROM OLD.region_code)
     OR (OLD.cell IS NOT NULL AND NEW.cell IS DISTINCT FROM OLD.cell) THEN
    RAISE EXCEPTION 'REGION_PINNED: tenant % is pinned to % / %', OLD.tenant_id, OLD.region_code, OLD.cell USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER trg_tenant_directory_region_pin BEFORE UPDATE OF region_code, cell ON tenant_directory
  FOR EACH ROW EXECUTE FUNCTION tenant_directory_region_pin();

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'control_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON master.slug_reservations, master.tenant_lifecycle_requests TO control_app;
    END IF;
END $$;

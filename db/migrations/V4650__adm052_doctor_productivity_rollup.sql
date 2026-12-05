SET lock_timeout = '5s';
-- ADM-052: doctor productivity on the OPS-010 daily rollup, so the report reads rollups only.
-- consult_minutes = summed consult time (start to end tap) of consults that ended; consults = how many; scheduled_minutes = the
-- doctor's working-hours minutes of that weekday. Utilisation = SUM(consult_minutes) / SUM(scheduled_minutes) over the range.
-- Defaulted columns on an existing tenant table: RLS and FORCE RLS were enabled by V2290 and are unchanged. No PHI.
ALTER TABLE doctor_daily_metrics
  ADD COLUMN consults          int           NOT NULL DEFAULT 0,
  ADD COLUMN consult_minutes   numeric(10,2) NOT NULL DEFAULT 0,
  ADD COLUMN scheduled_minutes int           NOT NULL DEFAULT 0;
SELECT enforce_tenant_rls('doctor_daily_metrics');

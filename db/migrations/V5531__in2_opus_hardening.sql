SET lock_timeout = '5s';
-- IN-2 Opus gate hardening (#6, #7, #8). Additive; nothing existing is rewritten.

-- #7 COM-058: a complaint's patient and assignee must belong to the same clinic (a plain FK check ignores RLS). patients and staff
-- already have UNIQUE (tenant_id, id). NOT VALID first (new writes checked at once), then VALIDATE (complaints is new and small).
ALTER TABLE complaints ADD CONSTRAINT fk_complaints_tenant_patient FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id) NOT VALID;
ALTER TABLE complaints ADD CONSTRAINT fk_complaints_tenant_assignee FOREIGN KEY (tenant_id, assigned_staff_id) REFERENCES staff (tenant_id, id) NOT VALID;
ALTER TABLE complaints VALIDATE CONSTRAINT fk_complaints_tenant_patient;
ALTER TABLE complaints VALIDATE CONSTRAINT fk_complaints_tenant_assignee;

-- #8 COM-058: complaint_events is append-only: UPDATE was already refused, DELETE now is too (same function, same error).
CREATE TRIGGER trg_complaint_events_no_delete BEFORE DELETE ON complaint_events
  FOR EACH ROW EXECUTE FUNCTION complaint_events_no_update();

-- #6 PLT-051: one open alert-sourced case per category and clinic, enforced by the database so two concurrent outbox deliveries
-- cannot both open one (IncidentService.openFromAlert treats the duplicate-key as "already open").
-- migration-lint: allow MIG-001 Flyway runs in a transaction so CONCURRENTLY cannot be used; master.incident_cases is new and tiny (lock_timeout 5s)
CREATE UNIQUE INDEX uq_incident_cases_open_alert ON master.incident_cases (category, (affected_tenant_ids[1])) WHERE source = 'alert' AND status <> 'closed';

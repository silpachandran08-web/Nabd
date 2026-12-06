SET lock_timeout = '5s';
-- IDC-037: the staff member's Nabd Practitioner (identity.practitioners.id as text; the identity plane has no foreign key into this one by design).
-- Null until the clinic links a doctor; written only through iam.api.StaffPractitionerRefs. Registrations and their verification live in the
-- identity plane (db/identity/migrations/V4), shown to every facility whose staff point at the same Practitioner.
ALTER TABLE staff ADD COLUMN practitioner_ref text;
ALTER TABLE staff ADD CONSTRAINT chk_staff_practitioner_ref
  CHECK (practitioner_ref IS NULL OR practitioner_ref ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$') NOT VALID;

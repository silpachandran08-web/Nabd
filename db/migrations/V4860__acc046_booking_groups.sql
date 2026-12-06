SET lock_timeout = '5s';
-- ACC-046: siblings booked back-to-back in one flow share a booking_group_id (all or none; a hybrid clinic reviews them as one card).
ALTER TABLE appointments ADD COLUMN booking_group_id uuid NULL;
-- migration-lint: allow MIG-001 the new column is NULL on every existing row, so the partial index starts empty; CONCURRENTLY hangs Flyway
CREATE INDEX idx_appointments_booking_group ON appointments (tenant_id, booking_group_id) WHERE booking_group_id IS NOT NULL;

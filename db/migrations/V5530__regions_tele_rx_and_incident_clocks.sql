SET lock_timeout = '5s';
-- OPS-061 gate fix (CLN-060, PLT-051): which market applies the India TPG tele-Rx lists, and the hours of its regulator breach clocks, are
-- region data, not an equals on a region code. Defaults keep every other market as before (no TPG lists, no clock).
ALTER TABLE regions ADD COLUMN IF NOT EXISTS tele_rx_lists_apply boolean NOT NULL DEFAULT false;
ALTER TABLE regions ADD COLUMN IF NOT EXISTS incident_cert_hours int;
ALTER TABLE regions ADD COLUMN IF NOT EXISTS incident_board_hours int;
ALTER TABLE regions ADD CONSTRAINT regions_incident_hours_pos CHECK ((incident_cert_hours IS NULL OR incident_cert_hours > 0) AND (incident_board_hours IS NULL OR incident_board_hours > 0)) NOT VALID;
-- India: CERT-In 6 h, Data Protection Board 72 h (DPDP).
UPDATE regions SET tele_rx_lists_apply = true, incident_cert_hours = 6, incident_board_hours = 72 WHERE code = 'IN';

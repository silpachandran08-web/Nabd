SET lock_timeout = '5s';
-- PHL-015: a partly dispensed prescription keeps its balance open for a later visit, and a refill Rx tracks how often it was filled.
-- Re-runnable: every statement is IF NOT EXISTS / OR REPLACE.
--   refill_count_allowed : refills the prescription allows after the first fill (the most any in-house line has; the gate checks each line)
--   refill_interval_days : least days between two refills; the shortest sig duration of the in-house lines, NULL when none is readable
--   fills_done           : dispenses recorded against the entry (one per bill)
--   last_fill_at         : when the last of them was billed
--   balance_notified_at  : when the patient was last sent "ready for pickup" (makes the notify action idempotent per day)
-- Entries created before this migration keep fills_done = 0: they have no refill interval to enforce and are not listed as open balances.
ALTER TABLE pharmacy_worklist_entries
  ADD COLUMN IF NOT EXISTS refill_count_allowed int CHECK (refill_count_allowed BETWEEN 0 AND 5),
  ADD COLUMN IF NOT EXISTS refill_interval_days int CHECK (refill_interval_days BETWEEN 1 AND 365),
  ADD COLUMN IF NOT EXISTS fills_done           int NOT NULL DEFAULT 0 CHECK (fills_done >= 0),
  ADD COLUMN IF NOT EXISTS last_fill_at         timestamptz,
  ADD COLUMN IF NOT EXISTS balance_notified_at  timestamptz;
-- migration-lint: allow MIG-001 small per-clinic table and CONCURRENTLY cannot run in the Flyway transaction
CREATE INDEX IF NOT EXISTS idx_pharmacy_worklist_balances ON pharmacy_worklist_entries (tenant_id, signed_at DESC, id DESC) WHERE fills_done > 0;

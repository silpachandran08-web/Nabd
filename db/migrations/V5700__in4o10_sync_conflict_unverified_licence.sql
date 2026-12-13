SET lock_timeout = '5s';
-- IN4-O10: an offline Schedule H1 bill from a clinic whose drug licence is not yet verified syncs (the drug is already handed over) and is raised here for operator review.
ALTER TABLE sync_conflicts DROP CONSTRAINT IF EXISTS sync_conflicts_type_chk;
ALTER TABLE sync_conflicts ADD CONSTRAINT sync_conflicts_type_chk
  CHECK (type IN ('oversold','price_changed','expired_batch','rx_unlinked','rx_already_dispensed','unverified_licence')) NOT VALID;
ALTER TABLE sync_conflicts VALIDATE CONSTRAINT sync_conflicts_type_chk;

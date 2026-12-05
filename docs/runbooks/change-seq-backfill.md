# change_seq backfill and NOT NULL (OPS-006)

V2603 added `change_seq` to nine synced tables (queue_entries, appointments, invoices, prescriptions, vitals, waitlist_entries, procedure_orders, administration_orders, patients). Rows untouched since then have NULL (readers treat it as 0). To finish on an existing database:

1. Deploy V4980-V4982. New and updated rows are numbered by the trigger as before; V4980 adds an unvalidated `<table>_change_seq_nn` CHECK on each table.
2. Run the backfill once: start one instance with `app.maintenance.change-seq-backfill.enabled=true` (`ChangeSeqBackfillJob`). It numbers old rows per tenant in batches of 2,000 through `change_seq_backfill_batch()`, one short transaction each, without changing `updated_at` or any other column (signed prescriptions included: V4980 lets exactly that one-column change through the signed-final guard). One audit row per tenant (`maintenance.change_seq_backfill`). Re-runnable; turn the property off afterwards.
3. NOT NULL: as the migration owner, `SET lock_timeout = '5s'; SELECT change_seq_finalize();`. For each table with no NULL left it validates the CHECK, sets NOT NULL and drops the CHECK; tables that still have NULLs are skipped. The result lists the tables that are done. V4981 already ran it once, so a fresh or already-numbered database needs nothing.

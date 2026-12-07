# Outbox, sessions, login attempts and WhatsApp messages: partitions and age-drop (OPS-069)

Sources: DP-11, MF-65, SEC-28, DP section 4 priorities 2 and 3, T-209. Builds on OPS-068 (`audit-partitioning.md`, same technique) and replaces
the scheduled row-by-row DELETE of OPS-013 for these tables. Migration: `V5450__ops069_partition_high_churn_tables.sql`.

## 1. Why

The four tables are written and expired all day. A DELETE of old rows leaves dead tuples that autovacuum must clean while the clinic
traffic runs; an outbox that is also a work queue suffers most. A partition that is wholly past retention leaves as one `DROP TABLE`:
no dead tuples, no vacuum, no lock longer than the detach.

## 2. Shape

| Table | Key | Period | Retention (age-drop) | PK / unique after conversion |
|---|---|---|---|---|
| `outbox_events` | `created_at` | ISO week, UTC | 90 days (the dead-row retention, `app.purge.outbox-dead-days`) | `(id, created_at)` |
| `sessions` | `created_at` | month, UTC | 30 days after the last `expires_at` or `revoked_at` (`app.purge.sessions-days`) | `(id, created_at)`, `UNIQUE (token_hash, created_at)` |
| `login_attempts` | `attempted_at` | month, UTC | 90 days (`app.purge.login-attempts-days`) | `(id, attempted_at)` |
| `whatsapp_messages` | `created_at` | month, UTC | 24 months (`app.purge.messages-months`), never a month with a legal hold | `(id, created_at)`, `UNIQUE (wamid, created_at)` |

Per table `T`: `T` (partitioned parent), `T_yYYYYmMM` or `T_yYYYYwWW` (one per period, created ahead: 5 weeks, 3 months), `T_default`
(never loses a row if a period was not created in time). The old table is not kept: see section 5.
Native partitioning, not pg_partman: the extension is not in the test image and not installed anywhere (same decision as OPS-068).

The parent keeps the old table's columns in order, defaults, CHECKs, FKs, indexes, row and statement triggers, forced RLS with the four
per-command policies (`enforce_tenant_rls`, with the `login_attempts` null arm) and the old ACL. Each partition has its own forced policies
and no grant for `nabd_app` or `nabd_reports`: rows are reached only through the parent. The parent and the partitions are owned by
`nabd_definer`, because adding and detaching a partition needs the owner of the parent and the runtime caller is a SECURITY DEFINER function.
A partition's indexes are renamed to `<parent index>_yYYYYmMM` so plans and plan pins name the parent's index.

### 2.1 What changed for callers

- A unique index must contain the partition key. `sessions.token_hash` and `whatsapp_messages.wamid` are unique per `(value, created_at)`
  from now on; `outbox_events.id` and `login_attempts.id` are unique in practice (one identity sequence) and no longer by constraint.
  Nothing in the code uses `ON CONFLICT` on these columns. A lookup by `token_hash` or `wamid` probes every partition's index (3 to 4 sessions
  months, up to 25 message months): fine at this size, and the reason retention is enforced at all.
- `claim_outbox_events` (both variants) and `find_session_by_token_hash` return the table's row type. A renamed table keeps its old row type,
  so the migration drops these functions and the view `outbox_cloudevents` before the swap and re-creates them from their own definitions,
  with the same grants, afterwards. Their bodies are unchanged; `FOR UPDATE SKIP LOCKED` works across partitions (test).
- `UPDATE ... WHERE id = ?` (outbox completion, session revoke) has no partition key and probes each partition's primary key. Outbox weeks are
  few (90 days is 13 weeks) so this stays cheap; it is the reason outbox retention is capped.

## 3. Functions (V5450)

| Function | Does |
|---|---|
| `partition_config(table)` | the four tables, their key, period, lead and RLS null arm |
| `partition_ensure(table, from = now, to = null)` | creates every period that overlaps the range (default: now to now + lead). A period is built standalone and ATTACHed (SHARE UPDATE EXCLUSIVE on the parent, writers do not wait). A period whose rows are already in the default partition is skipped with a warning |
| `partition_drop_expired(table, keep, now = now())` | drops the OLDEST partition whose whole range ends at or before `now - keep` and that `partition_droppable` accepts; returns its name or NULL. One partition per call so the parent lock is held for one detach. Lock timeout 5 s: gives up and retries next night. Refuses `keep` under one day |
| `partition_droppable(table, part, cutoff)` | the safety rule below, evaluated once without a lock and again under the parent's ACCESS EXCLUSIVE lock |
| `partition_default_rows(table)` | rows in the default partition; the job logs a warning when above zero |

### 3.1 What age-drop never removes

| Table | A partition past retention is kept while it holds |
|---|---|
| `outbox_events` | any row `pending` or `processing` (an undelivered event). `done` and `dead` rows go with the week |
| `sessions` | any row with `expires_at` or `revoked_at` at or after `now - keep`. A live session has `expires_at` in the future, so it is never dropped, however old its month |
| `login_attempts` | nothing (telemetry) |
| `whatsapp_messages` | any message of a tenant under a tenant-scope legal hold, or of a patient under a patient-scope hold (same predicate as `purge_whatsapp_messages`). The month is kept online; nothing archives it yet |

A kept partition is retried every night and logged as a NOTICE by the function.

## 4. Jobs (the owning modules call the functions; `shared.PartitionMaintenance` is the loop)

| Job (ShedLock name) | Module | Does |
|---|---|---|
| `sessions-partitions`, `login-attempts-partitions` (`AuthPurgeJob`) | iam | ensure, then drop expired, per table |
| `messages-partitions` (`WhatsAppMessagePurgeJob`) | messaging | the same for `whatsapp_messages` |
| `outbox-purge` (`OutboxPurgeJob.scheduled`) | common | the batch purge of done rows (7 days) and dead rows (90 days) as before, then ensure and drop weeks |

All run at 03:15 cell-local (`app.purge.cron`). Failures propagate so `job_failures_total{job}` counts them; the three new names are in the
3-nights alarm list (`monitoring.tf`). Retired: the scheduled DELETE of `sessions`, `login_attempts` and `whatsapp_messages`
(`purgeSessions`, `purgeLoginAttempts`, `purge`): their cron is `app.purge.delete-cron`, default `-` (never). The methods and the V1541/V4050
functions stay as a manual tool for rows that fell into a default partition. The outbox keeps its 7-day delete of `done` rows: a week cannot be
dropped while one undelivered row is in it, so the batch purge is what keeps a busy week small in the meantime.

## 5. Migration cost and lock

One transaction. The four tables are locked ACCESS EXCLUSIVE together (a short window instead of four), then each is: read (indexes,
constraints, triggers, ACL, dependent functions and views) -> dependents dropped -> old table and its schema-level names renamed ->
new parent, keys, FKs, indexes, default partition and periods built -> rows copied as they are (ids, timestamps) -> counts and a hash of
every row compared -> identity sequence moved on -> triggers, RLS, grants, owner -> dependents re-created -> old table dropped. Any mismatch
aborts the migration and nothing changes.

The old table is dropped in the same transaction, unlike `audit_log_unpartitioned` (OPS-068), on purpose: these tables hold phone numbers,
IP addresses, user agents, refresh-token hashes and event payloads, and a kept copy would sit outside erasure (PLT-048), retention (PLT-049)
and the age-drop. It is renamed inside the transaction, so no running code reads it. Take a backup or a Neon branch before the deploy: that is the rollback. A table over 256 MB (with indexes) is refused: the lock would be too long for the API's 5 s statement timeout. Then use
section 6; the migration afterwards finds the table partitioned and only installs the functions. The migration is safe to re-run.

## 6. Online conversion for a large table (runbook; not automated)

1. Create the partitioned `T_new` by hand with the same DDL as the migration (copy the `CREATE TABLE ... LIKE` and the key, FK and index statements).
2. Create `partition_ensure`'s periods for the whole range of data: `partition_ensure` works on `T_new` once it is renamed in step 5, so build the first periods by hand.
3. Dual-write: a trigger on `T` copies every INSERT, UPDATE and DELETE to `T_new` by id.
4. Backfill `T` into `T_new` in id ranges of 10 000 with a pause (`ON CONFLICT (id, key) DO NOTHING`), compare counts and a row hash.
5. Swap in one short transaction under `lock_timeout = 2s`: rename `T` to `T_old`, `T_new` to `T`, move the sequence, re-create the dependent functions and the view; drop `T_old` once the counts match.
6. Run V5450: it finds the table partitioned and installs the functions only.

## 7. Rollback

Restore the backup or Neon branch taken before the deploy, then deploy the previous release. Rows written after the conversion exist only in the
partitioned tables. Going back by migration is not offered: it would be a second copy of every row under the same lock.

## 8. Not built / open

- Comms Gateway database: its `outbound_messages` (the successor of `whatsapp_messages`, COM-008) is not converted. Its idempotency key
  `UNIQUE (tenant_id, request_id, channel)` and `provider_message_id UNIQUE` cannot hold across partitions without a lookup table, and the Gateway
  has its own migration track. Needs a design decision (DECISIONS_PENDING).
- Legal-hold archive of `whatsapp_messages`: a held month stays online; there is no archive store for messages.
- Retention values are the existing OPS-013 defaults. The CERT-In 180-day floor for security logs (PLT-049) may apply to `login_attempts`; see DECISIONS_PENDING.
- A kept partition (undelivered, live, held) is logged every night; there is no alert on a partition that stays kept for long.

# Slow-query log and pg_stat_statements (P-04)

Local and LAN only. Production is a separate item (P-14). This is config only: no repo migration, because creating the extension needs superuser.

## Turn it on
Run as a superuser (`sudo -u postgres psql` on the LAN server, or your own role on local Homebrew):

1. Load the library and log statements slower than 200 ms:
   ```sql
   ALTER SYSTEM SET shared_preload_libraries = 'pg_stat_statements';
   ALTER SYSTEM SET log_min_duration_statement = '200ms';
   ```
   If `shared_preload_libraries` already lists other libraries, keep them in the list (`SHOW shared_preload_libraries;` first).
2. Restart Postgres. A reload is not enough for `shared_preload_libraries`:
   - local: `brew services restart postgresql@<n>`
   - LAN: `sudo systemctl restart postgresql@<version>-main`
3. Set tracking. The parameter only exists once the library is loaded, so this has to come after the restart:
   ```sql
   ALTER SYSTEM SET pg_stat_statements.track = 'top';
   SELECT pg_reload_conf();
   ```
4. In the application database (`nabd` or `nabd_dev`): `CREATE EXTENSION IF NOT EXISTS pg_stat_statements;`

## Check
```sql
SHOW shared_preload_libraries;          -- pg_stat_statements
SHOW log_min_duration_statement;        -- 200ms
SELECT pg_sleep(0.3);                   -- must appear in the server log as "duration: 3xx ms"
SELECT query, calls, round(mean_exec_time::numeric, 1) AS mean_ms, round(total_exec_time::numeric) AS total_ms
FROM pg_stat_statements ORDER BY total_exec_time DESC LIMIT 10;
```
Take the top-10 list after a k6 run (P-05). It is the evidence for P-11 and P-12. Run `SELECT pg_stat_statements_reset();` before the run so the list covers only that run.

The log can hold literal values from slow statements, which may include PHI. Keep the log on the host, do not paste raw lines into tickets, and use the normalised `query` text from `pg_stat_statements` instead (its parameters are shown as `$1`, `$2`).

## Turn it off (rollback)
```sql
DROP EXTENSION IF EXISTS pg_stat_statements;   -- in each database where it was created
ALTER SYSTEM RESET pg_stat_statements.track;
ALTER SYSTEM RESET log_min_duration_statement;
ALTER SYSTEM RESET shared_preload_libraries;   -- or SET it back to the earlier list
```
Then restart Postgres.

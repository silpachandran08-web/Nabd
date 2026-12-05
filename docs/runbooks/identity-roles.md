# Identity plane roles (IDC-032)

The `identity` schema has its own owner and runtime role and shares nothing with the tenant plane.

| Role | Login | Does |
|---|---|---|
| `nabd_identity_owner` | yes | owns the schema and all objects; runs `IdentityMigrateMain` only |
| `nabd_identity` | yes | runtime DML (default privileges); owns nothing; no grant on tenant tables |
| `nabd_app`, `nabd_reports` | yes | hold nothing on `identity.*`, ever |

## Provision a region database (once, in order)
1. `infra/db/bootstrap-roles.sql` (tenant roles), then the tenant migrate job.
2. As superuser: `psql -v ON_ERROR_STOP=1 -v identity_owner_pw="$IDENTITY_OWNER_PW" -v identity_pw="$IDENTITY_PW" -d nabd -f infra/db/bootstrap-identity-roles.sql` (passwords from the secret manager; re-run rotates them).
3. Identity migrate job: `IDENTITY_MIGRATE_DB_URL`, `IDENTITY_MIGRATE_DB_USER=nabd_identity_owner`, `IDENTITY_MIGRATE_DB_PASSWORD`, main class `com.nabd.hms.identity.internal.IdentityMigrateMain`; files in `db/identity/migrations`.
4. App env: `app.identity.self-check.enabled=true` (Core refuses to start if `nabd_app` can touch `identity.*` or an identity table lacks enabled+forced RLS). Pool, once an identity table exists: `app.identity.db.url`, `.user` (default `nabd_identity`), `.password`.

Never edit an applied identity migration; new ones are `V2__...` in the same folder. Every identity table: `ENABLE` and `FORCE ROW LEVEL SECURITY`, functions granted to `nabd_identity` explicitly.

# Consent plane roles (IDC-040)

The `consent` schema has its own owner and runtime role and shares nothing with the tenant or identity planes.

| Role | Login | Does |
|---|---|---|
| `nabd_consent_owner` | yes | owns the schema, tables and the SECURITY DEFINER transition functions; runs `ConsentMigrateMain` only |
| `nabd_exchange` | yes | runtime: SELECT on the tables (row policy by `app.consent_tenant`) and EXECUTE on the transition functions; no INSERT/UPDATE/DELETE on any table |
| `nabd_app`, `nabd_reports` | yes | hold nothing on `consent.*`, ever |

## Provision a region database (once, in order)
1. `infra/db/bootstrap-roles.sql`, then the tenant migrate job; the identity roles if the identity plane is used.
2. As superuser: `psql -v ON_ERROR_STOP=1 -v consent_owner_pw="$CONSENT_OWNER_PW" -v exchange_pw="$EXCHANGE_PW" -d nabd -f infra/db/bootstrap-consent-roles.sql` (passwords from the secret manager; re-run rotates them).
3. Consent migrate job: `CONSENT_MIGRATE_DB_URL`, `CONSENT_MIGRATE_DB_USER=nabd_consent_owner`, `CONSENT_MIGRATE_DB_PASSWORD`, main class `com.nabd.hms.consent.internal.ConsentMigrateMain`; files in `db/consent/migrations`.
4. App env: `app.consent.db.url`, `.user` (default `nabd_exchange`), `.password`; signing keys `CONSENT_KEYS_FILE` or `CONSENT_KEYS_JSON` (a JWKS of EC P-256 private keys with kids; the first signs, all verify, so rotation overlaps). Without the pool the consent endpoints answer 503 `consent-plane-unavailable`; under the `prod` profile an artefact cannot be activated without a key.

Never edit an applied consent migration; new ones are `V3__...` in the same folder. Every consent table: `ENABLE` and `FORCE ROW LEVEL SECURITY`; functions are granted to `nabd_exchange` explicitly.
Open: the keys are a mounted secret, not a KMS key that never leaves the KMS (IDC-040 NFR); swap `ConsentSigner` for a KMS-backed signer when the regional KMS exists.

#!/usr/bin/env bash
# flyway validate + migrate on an empty DB, then (if SEED_SQL is set) on a seeded snapshot. Fails if > 180 s.
# Needs: PGURL host/port/db via env, a running Postgres, docker (flyway image). Not run in the sandbox without Docker.
set -euo pipefail
: "${DB_HOST:=localhost}" "${DB_PORT:=5432}" "${DB_NAME:=nabd}" "${DB_USER:=postgres}" "${PGPASSWORD:?set PGPASSWORD}"
# fw <db> <flyway args>: the tenant plane (db/migrations). fwp <dir> <schema> <db> ...: a plane with its own schema + history table (IDC-032/IDC-040).
fwp() { docker run --rm --network host -v "$PWD/$1:/flyway/sql:ro" flyway/flyway:10 \
  -url="jdbc:postgresql://$DB_HOST:$DB_PORT/$3" -user="$DB_USER" -password="$PGPASSWORD" ${2:+-schemas=$2 -defaultSchema=$2} "${@:4}"; }
fw() { fwp db/migrations "" "$1" "${@:2}"; }
# identity.* and consent.* tables exist only after their own migrations; without them classification_check --db sees their tags as stale
planes() {
  for f in bootstrap-roles bootstrap-identity-roles bootstrap-consent-roles; do  # the plane migrations reference these roles
    psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$1" -v ON_ERROR_STOP=1 -q -f "infra/db/$f.sql" \
      -v migrator_pw=ci -v app_pw=ci -v reports_pw=ci -v identity_owner_pw=ci -v identity_pw=ci -v consent_owner_pw=ci -v exchange_pw=ci
  done
  fwp db/identity/migrations identity "$1" migrate validate
  fwp db/consent/migrations consent "$1" migrate validate
}
start=$(date +%s)
psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d postgres -c "DROP DATABASE IF EXISTS ${DB_NAME}_empty" -c "CREATE DATABASE ${DB_NAME}_empty"
fw "${DB_NAME}_empty" migrate validate
planes "${DB_NAME}_empty"
if [ -n "${SEED_SQL:-}" ]; then  # snapshot produced by the perf seed (OPS-031), restored at the previous release schema
  psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d postgres -c "DROP DATABASE IF EXISTS ${DB_NAME}_seeded" -c "CREATE DATABASE ${DB_NAME}_seeded"
  psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "${DB_NAME}_seeded" -v ON_ERROR_STOP=1 -f "$SEED_SQL"
  fw "${DB_NAME}_seeded" migrate validate
fi
elapsed=$(( $(date +%s) - start )); echo "migrate-check: ${elapsed}s"
[ "$elapsed" -le 180 ] || { echo "migrate-check: over the 3 min budget"; exit 1; }

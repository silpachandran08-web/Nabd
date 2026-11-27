#!/usr/bin/env bash
# IDC-026/IDC-027: `cedar validate` for every policy file in policies/ and policies/bundle/ against its schema; a schema error or a warning fails.
# Also the gate's own test: a policy with a known schema error must be rejected, so a broken gate cannot pass silently.
# Needs the cedar CLI on PATH (CI job cedar-validate installs the pinned release). Usage: policies/validate.sh
set -euo pipefail
cd "$(dirname "$0")"
cedar --version
for f in *.cedar; do
  echo "validate $f"
  cedar validate --schema nabd.cedarschema --policies "$f" --deny-warnings
done
# IDC-027: the product bundle (loaded by the backend; the same files are validated again at startup, which fails closed)
for f in bundle/*.cedar; do
  echo "validate $f"
  cedar validate --schema bundle/nabd.cedarschema --policies "$f" --deny-warnings
done
if cedar validate --schema nabd.cedarschema --policies test-fixtures/schema-error.cedar >/dev/null 2>&1; then
  echo "FAIL: test-fixtures/schema-error.cedar passed validation, the gate does not catch schema errors"; exit 1
fi
echo "ok: test-fixtures/schema-error.cedar is rejected"

# PLT-062 QA verdict: PASS-WITH-GAPS (two production defects, D1 data-destructive, need a fix before real use)
- AC1 PARTIAL: saga into the IN cell proven (real cell commands + fake-cell saga), not joined end to end; the under-10-min check runs against a fake.
- AC2 PARTIAL: compensation runs in reverse and TENANT_LIVE guards go_live/create_tenant, but see D1; no operator REST/UI for retry/undo.
- AC3 MET: replay returns the stored result, key reuse with another body gives 422, parallel same-key is safe (tests run).
- AC4 PARTIAL: two distinct approvers enforced on both sides, sessions revoked; owner notification not asserted.
- AC5 MET: region pin trigger and saga check, WRONG_CELL 422 (tests run). AC6 MET for a lost response, D2 for exhausted retries. AC7 MET (branch copy_config, same brand and region, OWNER_MISMATCH).
- D1 (prod, data loss): compensate invite_owner/seed_presets is accepted (200) on a live clinic, and the saga undoes them after a lost go_live answer: staff deleted. Tests: Plt062QaCellProvisioningTest, Plt062QaSagaTest (red when enabled, @Disabled now).
- D2 (prod): a step with unknown outcome after retries is not compensated and retry then fails TENANT_EXISTS; job stuck in failed.
- Run: backend 11 classes tests=81 failures=2 (both mine; one test bug fixed, D1 proven), re-run of my classes 10/0 fail, 1 skipped; control-plane 34 run, 2 red = D1/D2 as expected; CI scripts all pass.
- Not mine: ClinicClockUsageTest, DomainEventContractApiTest, classification_check, ApiContractGate/OpenApiSpec.

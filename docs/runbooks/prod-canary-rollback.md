# Production canary deploy and rollback (OPS-038)

Status: scripts and policy are in the repo and dry-run tested. **Needs external action**: the canary target group, `core-canary` Deployment and the pod label `track=canary|stable` on the metrics (DEC-21 decides the final mechanism; the shift command in `infra/prod-in/canary/canary.yaml` is the only thing to change). Nothing here has been run against prod-in.

## Policy (`infra/prod-in/canary/canary.yaml`)
- Peak windows are cell-local and live only in that file (prod-in: 10:00-13:00 and 17:00-20:00, cell timezone). A deploy request inside a window is refused (exit 2) unless it is a hotfix with a named approver.
- Traffic goes 5% -> 25% -> 100%. Each of the first two stages is analysed for 10 minutes (a sample per minute) comparing canary and baseline.
- Abort when the canary 5xx rate is more than 1 percentage point above baseline, or its p95 is more than 20% above baseline. Missing metrics are an error, never "healthy".
- On abort the script sets canary weight to 0 and points the canary Deployment back at the previous digest. Deadline 120 s; a miss exits 4 and pages.
- Releases with a migration: run `python3 infra/prod-in/canary/canary.py expand-check <new db/migrations files>` first. Only expand-phase SQL (add, backfill, index) may ship in a canary release, so old and new pods share one schema. Contract steps (drop, rename, SET NOT NULL, type change) go in a later release. Databases roll forward only.

## Deploy
1. `canary.py guard --cell prod-in` (the `prod-in` workflow runs this and takes `hotfix` and `approver` inputs).
2. `canary.py run --cell prod-in --new <digest> --previous <digest>` is a dry run and prints every command. Add `--apply` with the production environment set (`CANARY_PROM_URL`, `CORE_RULE_ARN`, `CORE_STABLE_TG_ARN`, `CORE_CANARY_TG_ARN`).
3. Exit 0 = 100% on the new digest. Exit 3 = aborted and rolled back. Exit 4 = rollback missed 120 s: run the manual rollback below at once.

## One-click rollback
`canary.py rollback --cell prod-in --previous <digest> --apply`. Sessions are stateless JWT plus the session cache, so no user is signed out; confirm with a staging-in login held open across the drill.

## Drill (quarterly, staging-in)
1. Deploy a build that returns 5xx on a test route (or feed `--metrics-file` from `scripts/ci/test_ops038_canary.py` for the dry-run version).
2. Confirm abort at 5%, weight back to 0, previous digest running, total time under 5 minutes, and an open browser session still works.
3. Record date, digest, time taken and who ran it in the quarterly ops log.

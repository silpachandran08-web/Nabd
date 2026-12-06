# NabdReportingLateEvent (OPS-010)

**Meaning:** an event (visit, invoice, payment) arrived for a clinic day that is already closed in `day_closes`. `RollupProjector` left `tenant_daily_metrics` / `doctor_daily_metrics` unchanged and incremented `reporting_late_event_total`.

**Do:**
1. Find the tenant and day from the projector's warning log (ids only, no PHI) or `day_closes` rows closed before the event time.
2. If the figure must change, reopen the day; the reopen path calls `RollupProjector` recompute-from-source for that tenant-day.
3. If it fires repeatedly for one tenant, check for a stuck consumer or a clock/zone mismatch (`ClinicClock`).

Rule file: `infra/observability/reporting-rollup.rules.yml`.

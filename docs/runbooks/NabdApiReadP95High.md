# NabdApiReadP95High (P-09)

Warning (ticket). The p95 of staff API GET requests has been above 500 ms for 10 minutes. `/actuator` and the SSE stream `/v1/events` are excluded.

1. In the API dashboard, find the slow `uri` values: `histogram_quantile(0.95, sum by (le, uri) (rate(http_server_requests_seconds_bucket{method="GET"}[5m])))`.
2. Check DB time first: the top statements in `pg_stat_statements` (see `slow-queries.md`) and the Hikari pool wait.
3. Check host CPU and GC pauses on the core service. A deploy in the last hour is the first suspect: roll it back if the timing matches.
4. Note the slow endpoints and the cause in the ticket. The alert clears when p95 is back under 500 ms.

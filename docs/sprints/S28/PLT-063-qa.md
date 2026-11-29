# PLT-063 QA verdict: PASS-WITH-GAPS (QA-063-1 is a real blocker if the router host differs from the sign-in host; check:raw-api gate is red)
- AC1 PARTIAL: resolve returns the IN host from config and the page redirects at once; 300 ms not measured, no browser run. QA-063-1: the Control Plane has no CORS config, so a cross-origin call from the sign-in page fails its preflight.
- AC2 MET at API level (tests run): same status, shape and header names for known/unknown/unusable input, no timing split (median diff < 3 ms), X-Forwarded-For does not dodge the 429. Risk: the limiter is in memory per pod.
- AC3 MET (tests run): table holds a keyed HMAC (32 bytes) and region only; pepper not hard-coded; nothing logged on resolve or register; redirect host only from config.
- AC4 PARTIAL: Core ops summary is aggregates only (tests run). QA-063-2: the fleet projection keeps allowed top-level keys but not their values, so a cell can pass nested fields through.
- AC5 MET at control-plane level: a failing cell shows unavailable, others load. QA-063-3: a cell that answers 200 with an empty body shows as available.
- QA-063-4 (low): blank pepper env var makes every resolve return 500. Defect tests are @Disabled in Plt063QaLoginRouterTest (red when enabled).
- Gate: `pnpm check:raw-api` FAILS on app/(auth)/login/RouterSteps.tsx (await res.json(), not allowlisted); the engineer reported OK.
- Run: Core 51 tests 0 fail 3 skipped (known); my Core link test 3/3; control-plane 53 run, 0 fail, 4 skipped (mine); python checks green; staff-web login tests 24/24, whole suite 1257 pass 23 fail (others' files).
- NOT RUN: browser look at the login screen, the 300 ms timing, the cross-origin call in a real browser.

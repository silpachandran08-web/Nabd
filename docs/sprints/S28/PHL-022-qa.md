# PHL-022 QA (Sprint 28, e12): verdict PASS-WITH-GAPS
AC1 entry on H1 sale (Nabd + paper Rx, multi-line, non-H1 none, no address, per-batch legs, gapless under 5 parallel sales) MET; AC2 append-only (app role, purge flag, boundary day) MET; AC3 export CSV/PDF PARTIAL (D2, D3; 3-year <10 s NOT RUN); AC4 correction MET except D1, void NOT MET (D4); AC5 retention PARTIAL (D5); AC6 no-pharmacist warning NOT RUN.
D1 medium: a second correction of the same original copies the ORIGINAL row, so the first fix is silently lost (confirmed, test fails when enabled).
D2 low: PDF prints non-Latin names (Arabic/Hindi) as '?'; no 500; CSV keeps real text (confirmed).
D3 low: export/read of patient name+address writes no audit event; only corrections are audited (confirmed).
D4 medium: void of an H1 invoice restocks but register keeps the issue row, no reversing entry (confirmed; engineer-disclosed).
D5 medium: nothing sets app.register_purge, so no retention/archival job exists (confirmed).
Also held: 403/401, cross-tenant 404, RLS write block, idempotent replay and 400 without key, event/audit carry no PHI, CSV =+-@ guard, date validation, Feb-29 +3y, H1 return refused 422.
Tests: S28QaPhl022RegisterApiTest + Phl022ControlledRegisterApiTest: 34 run, 0 fail, 5 skipped (D1-D5 @Disabled); each D test run enabled and failed as expected. Not run: full suite.
Branch team/s28-e12, SHA below (see git log).

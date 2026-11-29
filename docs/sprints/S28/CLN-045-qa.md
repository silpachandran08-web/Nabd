# CLN-045 QA (team/s28-e7): PASS-WITH-GAPS
- AC1 (routine follow-up < 60 s): PARTIAL. 7 taps, no typing, from code (ROUTINE_FOLLOW_UP_TAPS). Timed/browser run NOT RUN.
- AC2 (Quick to Full, no loss): PARTIAL. One shared note/diagnosis/Rx state, one RxPanel (unit tests). Browser round trip NOT RUN.
- AC3 (allergy flow intact): MET by source: only RxPanel/useRxSigning sign, server re-checks, Done stricter than full. Not exercised in a browser.
- AC4 (other specialties only if profile enables): MET. V3860 GP-only, idempotent, version 3; API test Cln045QuickConsultProfileApiTest 2/2 pass.
- Safety: no clinical-safety defect. Low defect D1: chip toggle removes the first substring match from typed Subjective text (test skipped, CLN-045-D1).
- Low observations: O1 persistent "full" flag shared per browser; O2 amendment draft lost on layout switch; O3 Done disabled with no reason in one state.
- Pins s23-com052 and s24-cln043: s24 consult-bar pin tightened (QuickActionBar first child of centerCol); both pass.
- Backend 34 tests, 0 failures (3 pre-existing skips in Ops003S9QaTest). Other stories' staff-web failures (27) not mine.

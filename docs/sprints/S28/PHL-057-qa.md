# PHL-057 QA: PASS-WITH-GAPS (tests d0fb2046)
AC1 server latency MET (20 runs p80 79 ms, p95 94 ms); the 60 s human timing is NOT MEASURED. AC2 MET via API (child under 19 is refused: gap). AC3 MET (variants, concurrent create, wildcards, RLS) except D1. AC5 MET (409 duplicate-test-in-order, nothing written).
AC4 India PARTIAL: exempt and taxable math verified (18.02 tax, whole-rupee total) only when the head is classified by SQL; KSA flat VAT verified; KSA nationality rule NOT MET (D3).
Runs: backend Phl057QaLabWalkInApiTest 30 (27 pass, 3 skipped D1/D3/D4) + engineer's 13 pass; staff-web QA node test 12 (11 pass, 1 skipped D2). Playwright, ApiContractGate, full suite NOT RUN.
D1 Medium: referrer name under 2 chars or 1-char regNo gives 500 (table CHECK); validate in the DTO or service (400).
D2 Medium: LabFrontDesk uses api.post (fresh Idempotency-Key per call), so a retry double-books; use keyFor/keyedPost and dropKey.
D3 High (AC gap): no nationality on patient, request or FlatVat; add the field and a KSA rule (T-291).
D4 High: LabCatalogueService writes only tax_code; tax_category and sac_hsn stay NULL, so no healthcare exemption or VAT is applied (lines show NIL, no SAC); set them when a lab test or panel is created.

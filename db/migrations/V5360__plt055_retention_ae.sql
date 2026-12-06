SET lock_timeout = '5s';
-- PLT-055: UAE (AE) clinical retention. The spec states one period: 25 years for medical records "where required". Set it as both the period
-- and the floor so the existing retention_policies_floor CHECK stops anyone lowering it. confirmed_at stays NULL: the job never acts on the
-- row until the DPO / UAE counsel confirm it (no API sets it). Emirate (Abu Dhabi / Dubai) variations and the other AE classes are not
-- stated anywhere: left as placeholders and logged in DECISIONS_PENDING. IN, SA and QA rows are not touched. Re-runnable.
UPDATE retention_policies SET retention_period = interval '25 years', floor_period = interval '25 years', needs_legal_check = true,
       legal_basis = 'PLT-055 spec: UAE medical records kept 25 years where required; period and floor set to that. NEEDS LEGAL CHECK: emirate variations (Abu Dhabi, Dubai) and applicability per facility not stated; pending DPO and UAE counsel'
 WHERE market = 'AE' AND data_class IN ('clinical_opd', 'clinical_inpatient') AND confirmed_at IS NULL AND retention_period IS NULL;

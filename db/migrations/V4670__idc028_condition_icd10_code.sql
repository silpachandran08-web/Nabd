SET lock_timeout = '5s';
-- IDC-028: a condition carries a structured ICD-10 code, so the sensitivity floor no longer depends on codes typed inside free
-- text. The spec's patient_conditions is chronic_conditions here (renaming it would break the registry triggers and every
-- reader); rows recorded before this column keep the text fallback in SensitivityLabeler. Constant-null add: metadata only.
ALTER TABLE chronic_conditions ADD COLUMN IF NOT EXISTS icd10_code text
  CONSTRAINT chronic_conditions_icd10_code_chk CHECK (icd10_code IS NULL OR icd10_code ~ '^[A-Z][0-9]{2}(\.[0-9A-Z]{1,4})?$');

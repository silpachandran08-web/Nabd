SET lock_timeout = '5s';
-- PHL-016: a pharmacist substitutes an equivalent stocked item (same ingredients, strength and form in the drug master) when the
-- prescriber did not forbid it and the patient agrees. The prescriber's choice (no_substitution) is set on the draft line and is
-- final once the prescription is signed (V51 trigger); the dispense line records the patient's consent and the reason.
-- Additive: existing rows keep no_substitution = false (the spec default) and a NULL consent (= not a substitution).
ALTER TABLE prescription_items ADD COLUMN IF NOT EXISTS no_substitution boolean NOT NULL DEFAULT false;
ALTER TABLE dispense_lines ADD COLUMN IF NOT EXISTS substitution_consent boolean;
-- consent present means a substitution: the patient agreed and a reason was given; the original item may be unstocked (NULL)
ALTER TABLE dispense_lines ADD CONSTRAINT dispense_lines_substitution_ck
  CHECK (substitution_consent IS NULL OR (substitution_consent AND btrim(COALESCE(substitution_reason, '')) <> '')) NOT VALID;
ALTER TABLE dispense_lines VALIDATE CONSTRAINT dispense_lines_substitution_ck;

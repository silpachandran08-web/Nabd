SET lock_timeout = '5s';
-- CLN-046: a glucose reading carries its unit and the context it was taken in. The value stays in vitals.blood_sugar (V100, was
-- always entered in mg/dL), so existing rows keep their meaning: a NULL glucose_unit means mg_dl. The unit and context belong
-- to the value (the upsert replaces them only when a new value arrives), so a mmol/L number is never read as mg/dL.
-- Not built here: resp_rate (no acceptance criterion needs it).
ALTER TABLE vitals
  ADD COLUMN IF NOT EXISTS glucose_unit    text CHECK (glucose_unit IN ('mg_dl', 'mmol_l')),
  ADD COLUMN IF NOT EXISTS glucose_context text CHECK (glucose_context IN ('fasting', 'random', 'post_prandial'));

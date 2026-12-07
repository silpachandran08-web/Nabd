SET lock_timeout = '5s';
-- CLN-057: a prescription line is allopathic (as before), homeopathic (remedy + potency + form + repetition) or ayurvedic
-- (a classical formulation from the clinic list + dose, anupana, timing, duration). The service validates the JSON shapes
-- and the line-kind rule (422 LINE_KIND_FIELDS); the CHECK keeps a row from carrying the wrong payload. Existing rows stay allopathic.
ALTER TABLE prescription_items
  ADD COLUMN IF NOT EXISTS line_kind text NOT NULL DEFAULT 'allopathic',
  ADD COLUMN IF NOT EXISTS remedy jsonb,
  ADD COLUMN IF NOT EXISTS herbal jsonb;
ALTER TABLE prescription_items ADD CONSTRAINT prescription_items_line_kind_ck
  CHECK (line_kind IN ('allopathic', 'homeopathic', 'ayurvedic')
     AND (remedy IS NULL OR (line_kind = 'homeopathic' AND jsonb_typeof(remedy) = 'object'))
     AND (herbal IS NULL OR (line_kind = 'ayurvedic' AND jsonb_typeof(herbal) = 'object'))
     AND (line_kind <> 'homeopathic' OR remedy IS NOT NULL)
     AND (line_kind <> 'ayurvedic' OR herbal IS NOT NULL)) NOT VALID;

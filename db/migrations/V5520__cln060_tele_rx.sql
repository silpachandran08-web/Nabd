SET lock_timeout = '5s';
-- CLN-060: India TPG 2020 tele-Rx drug lists as versioned, CSO-approved dictionary content, and the teleconsult context of a prescription.
-- (1) safety_dictionary_entries takes a new kind 'tele_rx_category': class_id is the list (list_o, list_a, list_b, prohibited), value the drug term.
--     No content is seeded here: a region's tele-Rx lists exist only once a CSO-approved version carrying them is activated, and until then
--     every medicine on an Indian teleconsult is a hard stop (unclassified = blocked, never allowed).
ALTER TABLE safety_dictionary_entries DROP CONSTRAINT IF EXISTS safety_dictionary_entries_kind_check;
ALTER TABLE safety_dictionary_entries ADD CONSTRAINT safety_dictionary_entries_kind_check
  CHECK (kind IN ('allergy_class', 'pregnancy_risk', 'controlled', 'not_the_stem', 'tele_rx_category')) NOT VALID;
ALTER TABLE safety_dictionary_entries VALIDATE CONSTRAINT safety_dictionary_entries_kind_check;
ALTER TABLE safety_dictionary_entries DROP CONSTRAINT IF EXISTS safety_dictionary_entry_class;
ALTER TABLE safety_dictionary_entries ADD CONSTRAINT safety_dictionary_entry_class
  CHECK ((kind IN ('allergy_class', 'tele_rx_category')) = (class_id IS NOT NULL)) NOT VALID;
ALTER TABLE safety_dictionary_entries VALIDATE CONSTRAINT safety_dictionary_entry_class;
ALTER TABLE safety_dictionary_entries DROP CONSTRAINT IF EXISTS safety_dictionary_entry_tele_list;
ALTER TABLE safety_dictionary_entries ADD CONSTRAINT safety_dictionary_entry_tele_list
  CHECK (kind <> 'tele_rx_category' OR class_id IN ('list_o', 'list_a', 'list_b', 'prohibited')) NOT VALID;
ALTER TABLE safety_dictionary_entries VALIDATE CONSTRAINT safety_dictionary_entry_tele_list;

-- (2) The teleconsult context a prescription was written under. tele_modality: what the doctor declared (video, audio, text); NULL on a
-- teleconsult booked as video means video. tele_consult_type: stamped at signing (first, follow_up) so the signed record keeps what applied.
-- Both NULL on an ordinary (non-teleconsult) prescription. Written only on a draft or in the signing UPDATE (V51 freezes the signed row).
ALTER TABLE prescriptions ADD COLUMN IF NOT EXISTS tele_modality text;
ALTER TABLE prescriptions ADD COLUMN IF NOT EXISTS tele_consult_type text;
ALTER TABLE prescriptions DROP CONSTRAINT IF EXISTS prescriptions_tele_modality_check;
ALTER TABLE prescriptions ADD CONSTRAINT prescriptions_tele_modality_check
  CHECK (tele_modality IS NULL OR tele_modality IN ('video', 'audio', 'text')) NOT VALID;
ALTER TABLE prescriptions DROP CONSTRAINT IF EXISTS prescriptions_tele_consult_type_check;
ALTER TABLE prescriptions ADD CONSTRAINT prescriptions_tele_consult_type_check
  CHECK (tele_consult_type IS NULL OR tele_consult_type IN ('first', 'follow_up')) NOT VALID;

SET lock_timeout = '5s';
-- CLN-057 (HOM-01, AYU-01): homeopathy long-case sections and the prakriti result, as CLN-044 field sets. Only the sections the
-- spec names are seeded (complaints with modalities, mentals, generals, past history, family history); anything beyond is for
-- the clinic's homeopath / the CSO to add as a later version. Labels are en only until translated. Each section saves on its own
-- (autosave), so an edit of one section never overwrites another.
INSERT INTO specialty_field_sets (id, profile_code, scope, json_schema, ui_hints) VALUES
('hom_complaints', 'HOM', 'visit',
 '{"type":"object","additionalProperties":false,"properties":{"complaints":{"type":"array","maxItems":30,"items":{"type":"object","additionalProperties":false,"properties":{"complaint":{"type":"string","maxLength":500},"modalities":{"type":"string","maxLength":1000}}}}}}',
 '{"fields":{"complaints":{"label":{"en":"Presenting complaints with modalities"},"widget":"repeater"}}}'),
('hom_mentals', 'HOM', 'visit',
 '{"type":"object","additionalProperties":false,"properties":{"mentals":{"type":"string","maxLength":4000}}}',
 '{"fields":{"mentals":{"label":{"en":"Mental symptoms"},"widget":"textarea"}}}'),
('hom_generals', 'HOM', 'visit',
 '{"type":"object","additionalProperties":false,"properties":{"generals":{"type":"string","maxLength":4000}}}',
 '{"fields":{"generals":{"label":{"en":"Generals"},"widget":"textarea"}}}'),
('hom_history', 'HOM', 'visit',
 '{"type":"object","additionalProperties":false,"properties":{"past_history":{"type":"string","maxLength":4000},"family_history":{"type":"string","maxLength":4000}}}',
 '{"fields":{"past_history":{"label":{"en":"Past history"},"widget":"textarea"},"family_history":{"label":{"en":"Family history"},"widget":"textarea"}}}');

-- ayu_patient v2: the prakriti becomes the questionnaire answers (V, P or K per question) and the computed mix in whole percent.
-- A v1 value (free text) stays readable; a client still on v1 gets 409 SCHEMA_VERSION_STALE and reloads.
INSERT INTO specialty_field_sets (id, version, profile_code, scope, json_schema, ui_hints) VALUES
('ayu_patient', 2, 'AYU', 'patient',
 '{"type":"object","additionalProperties":false,"properties":{"prakriti":{"type":"object","additionalProperties":false,"required":["answers","result"],"properties":{"answers":{"type":"array","maxItems":100,"items":{"type":"string","enum":["V","P","K"]}},"result":{"type":"object","additionalProperties":false,"required":["vata","pitta","kapha"],"properties":{"vata":{"type":"integer","minimum":0,"maximum":100},"pitta":{"type":"integer","minimum":0,"maximum":100},"kapha":{"type":"integer","minimum":0,"maximum":100}}}}}}}',
 '{"fields":{"prakriti":{"label":{"en":"Prakriti"},"widget":"prakriti"}}}');

UPDATE specialty_profiles p SET config = jsonb_set(config, '{fieldSets}',
    (SELECT jsonb_agg(f.id ORDER BY f.id) FROM (SELECT DISTINCT id FROM specialty_field_sets WHERE profile_code = p.code) f)),
  config_version = config_version + 1
 WHERE p.code = 'HOM';

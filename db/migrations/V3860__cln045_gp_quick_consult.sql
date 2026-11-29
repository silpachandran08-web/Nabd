SET lock_timeout = '5s';
-- CLN-045: the GP profile offers the quick-consult layout (config.quickConsult = true). Layout only: the note, diagnosis and
-- prescription use the same data and the same allergy checks as the full editor. Other profiles keep the full layout.
UPDATE specialty_profiles SET config_version = config_version + 1, config = config || '{"quickConsult":true}'::jsonb
WHERE code = 'GP';

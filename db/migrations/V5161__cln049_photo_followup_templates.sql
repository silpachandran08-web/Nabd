SET lock_timeout = '5s';
-- CLN-049: the patient's photo follow-up reminders (utility, EN). No name, no condition, no body site, no photo wording that
-- identifies a treatment: PHI-free (nfr). photo_followup_due carries the single-use upload link (slot type secure_link, valid 48 hours);
-- photo_followup_visit_due asks the patient to book a visit. Hindi and Arabic are not added: they need a native reviewer. Meta
-- approval is an external action.
INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, purpose) VALUES
('photo_followup_due','en','UTILITY','Hello, your clinic would like a follow-up photo from you. Please send it through this secure link: {{1}} The link works once and expires in 48 hours. If you have questions, contact the clinic.',ARRAY['https://nabd.example/u/x1']::text[],ARRAY['secure_link']::text[],'Asks the patient to send a follow-up photo through a one-time secure link'),
('photo_followup_visit_due','en','UTILITY','Hello, your clinic would like to see you for a follow-up. Please contact the clinic to book a visit. If you have questions, contact the clinic.',ARRAY[]::text[],ARRAY[]::text[],'Asks the patient to book a follow-up visit')
ON CONFLICT DO NOTHING;

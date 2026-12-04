SET lock_timeout = '5s';
-- CLN-052: the guardian's vaccine reminder (utility, EN). vaccine_due: one slot, the due date. vaccine_due_with_visit: the one
-- combined message when a booked visit falls within 3 days of a due dose (slots: due date, visit date). The child's name, the vaccine
-- and the dose are never in the message (PED-02, under-18: no marketing). Hindi and Arabic are not added: they need a native reviewer
-- (see DECISIONS_PENDING, CLN-052). Meta approval is an external action.
INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, purpose) VALUES
('vaccine_due','en','UTILITY','Hello, a scheduled vaccination for your child is due on {{1}}. Please contact the clinic to book a visit. If you have questions, contact the clinic.',ARRAY['12 March']::text[],ARRAY['date']::text[],'Tells the guardian a child''s vaccination is due'),
('vaccine_due_with_visit','en','UTILITY','Hello, a scheduled vaccination for your child is due on {{1}}. Your child already has a visit booked on {{2}}, so please plan for both on that visit. If you have questions, contact the clinic.',ARRAY['12 March','14 March']::text[],ARRAY['date','date']::text[],'One message covering a due vaccination and an already booked visit')
ON CONFLICT DO NOTHING;

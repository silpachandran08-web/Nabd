SET lock_timeout = '5s';
-- COM-047: the offer sent after a booking (purpose visit_intake_offer, COM-012 catalogue, UTILITY). Two slots: first name, doctor's
-- display name. The Flow token is the notification's extra last value and travels in the Flow button, not in the text. No health
-- wording in the message. The clinic's template (with its FLOW button bound to the published Flow id) is a Meta approval: external.
INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, buttons, purpose) VALUES
('visit_intake_offer','en','UTILITY','Hello {{1}}, your visit with {{2}} is booked. Tap the button below to fill in a short optional form before you arrive, so the clinic does not need to ask you again.',
 ARRAY['Asha','Dr Rao']::text[],ARRAY['patient_first_name','doctor_display_name']::text[],
 '[{"type":"FLOW","text":"Fill in now","flow_action":"data_exchange"}]'::jsonb,
 'Offers the optional pre-visit form after a booking')
ON CONFLICT DO NOTHING;

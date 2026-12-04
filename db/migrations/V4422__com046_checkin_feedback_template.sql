SET lock_timeout = '5s';
-- COM-046: the day-after check-in (purpose checkin_feedback; COM-012 catalogue, UTILITY). One slot: the doctor's display name. No
-- diagnosis, no medical wording, no variable at the start or end of the body (Meta rule). Three quick replies; their payloads
-- (CHECKIN_GOOD, CHECKIN_NOT_WELL, CHECKIN_TALK) are read by engagement.CheckinReplies. hi is a MACHINE DRAFT, unreviewed until a
-- native-speaking reviewer signs it off; kn and te follow with the next translation batch. Meta approval is an external action.
INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, buttons, purpose) VALUES
('checkin_feedback','en','UTILITY','Hello, we hope you are doing well. How are you feeling after your visit with {{1}}? Tap a button below to let the clinic know.',ARRAY['Dr Rao']::text[],ARRAY['doctor_display_name']::text[],
 '[{"type":"QUICK_REPLY","text":"Feeling good","payload":"CHECKIN_GOOD"},{"type":"QUICK_REPLY","text":"Not well","payload":"CHECKIN_NOT_WELL"},{"type":"QUICK_REPLY","text":"Talk to clinic","payload":"CHECKIN_TALK"}]'::jsonb,
 'Asks the patient the day after a visit how they are feeling'),
('checkin_feedback','hi','UTILITY','नमस्ते, उम्मीद है आप ठीक होंगे। {{1}} के साथ आपकी मुलाकात के बाद आप कैसा महसूस कर रहे हैं? क्लिनिक को बताने के लिए नीचे एक बटन दबाएं।',ARRAY['Dr Rao']::text[],ARRAY['doctor_display_name']::text[],
 '[{"type":"QUICK_REPLY","text":"अच्छा लग रहा है","payload":"CHECKIN_GOOD"},{"type":"QUICK_REPLY","text":"ठीक नहीं","payload":"CHECKIN_NOT_WELL"},{"type":"QUICK_REPLY","text":"क्लिनिक से बात करें","payload":"CHECKIN_TALK"}]'::jsonb,
 'Asks the patient the day after a visit how they are feeling')
ON CONFLICT DO NOTHING;

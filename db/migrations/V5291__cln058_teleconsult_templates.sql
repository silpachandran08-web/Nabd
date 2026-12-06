SET lock_timeout = '5s';
-- CLN-058: the three patient messages of a prepaid video consultation (utility, EN). PHI-free: no name, no doctor, no reason for the
-- visit. teleconsult_join carries the single-use joining link (slot type secure_link) and is only requested after payment.
-- Other languages need a native reviewer; Meta approval is an external action.
INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, purpose) VALUES
('teleconsult_confirmed','en','UTILITY','Hello, your video consultation is booked for {{1}} at {{2}}. We will send the joining link 10 minutes before. If you have questions, contact the clinic.',ARRAY['12 March','10:30']::text[],ARRAY['date','time']::text[],'Confirms a paid video consultation'),
('teleconsult_join','en','UTILITY','Hello, your video consultation starts at {{1}}. Please join here: {{2}} The link is for you only. If you have questions, contact the clinic.',ARRAY['10:30','https://nabd.example/v/x1']::text[],ARRAY['time','secure_link']::text[],'Sends the joining link shortly before a paid video consultation'),
('teleconsult_hold_expired','en','UTILITY','Hello, we did not receive the payment in time, so the video consultation slot was released. You can book again at any time. If you have questions, contact the clinic.',ARRAY[]::text[],ARRAY[]::text[],'Tells the patient the unpaid video slot was released')
ON CONFLICT DO NOTHING;

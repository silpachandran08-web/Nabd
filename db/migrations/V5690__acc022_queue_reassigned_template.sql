SET lock_timeout = '5s';
-- ACC-022: the WhatsApp update when the desk moves a waiting patient to another doctor (purpose queue_reassigned, COM-012 catalogue,
-- UTILITY). Three slots: first name, the new doctor's display name, the new token number. No clinical content. English only here:
-- hi/kn/te stay open (accepted gaps); hi-Latn, ta, ml and bn are MACHINE DRAFTS (as V5390) until a native speaker reviews them. Meta approval is external. The wording is a draft for product-owner review.
INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, purpose) VALUES
('queue_reassigned','en','UTILITY','Hello {{1}}, your visit has been moved to {{2}}. Your new token is {{3}}.',
 ARRAY['Asha','Dr Rao','14']::text[],ARRAY['patient_first_name','doctor_display_name','token_number']::text[],
 'Tells a waiting patient the desk moved them to another doctor, with the new token'),
('queue_reassigned','hi-Latn','UTILITY','Namaste {{1}}, aapki visit {{2}} ko di gayi hai. Aapka naya token {{3}} hai.',ARRAY['Asha','Dr Rao','14']::text[],ARRAY['patient_first_name','doctor_display_name','token_number']::text[],'Tells a waiting patient the desk moved them to another doctor, with the new token'),
('queue_reassigned','ta','UTILITY','வணக்கம் {{1}}, உங்கள் வருகை {{2}} அவர்களிடம் மாற்றப்பட்டுள்ளது. உங்கள் புதிய டோக்கன் {{3}}.',ARRAY['Asha','Dr Rao','14']::text[],ARRAY['patient_first_name','doctor_display_name','token_number']::text[],'Tells a waiting patient the desk moved them to another doctor, with the new token'),
('queue_reassigned','ml','UTILITY','നമസ്കാരം {{1}}, നിങ്ങളുടെ സന്ദർശനം {{2}} എന്നയാളിലേക്ക് മാറ്റി. നിങ്ങളുടെ പുതിയ ടോക്കൺ {{3}} ആണ്.',ARRAY['Asha','Dr Rao','14']::text[],ARRAY['patient_first_name','doctor_display_name','token_number']::text[],'Tells a waiting patient the desk moved them to another doctor, with the new token'),
('queue_reassigned','bn','UTILITY','নমস্কার {{1}}, আপনার ভিজিট {{2}}-এর কাছে সরানো হয়েছে। আপনার নতুন টোকেন {{3}}।',ARRAY['Asha','Dr Rao','14']::text[],ARRAY['patient_first_name','doctor_display_name','token_number']::text[],'Tells a waiting patient the desk moved them to another doctor, with the new token')
ON CONFLICT DO NOTHING;

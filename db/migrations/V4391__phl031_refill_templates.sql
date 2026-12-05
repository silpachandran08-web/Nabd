SET lock_timeout = '5s';
-- PHL-031: refill_reminder (self-serve classes), refill_visit_reminder (restricted classes: visit with the prescription) and refill_ready
-- (the pharmacist packed the refill). COM-012 catalogue, UTILITY. One slot: the patient's first name. No drug name, quantity or
-- medical wording (COM-014 lint), no variable at the start or end of a body (Meta rule). EN and HI only: the hi rows are MACHINE DRAFTS
-- (refill_visit_reminder cannot say "prescription": the COM-014 lint denies the word; see D-PHL031-4.)
-- until a native-speaking reviewer signs them off; kn/te are not added yet. Meta approval is an external action.
INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, purpose) VALUES
('refill_reminder','en','UTILITY','Hello {{1}}, your supply from the clinic pharmacy may be running low. Reply to this message or contact the clinic and we will get a refill ready for you.',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Reminds the patient a pharmacy supply is running low and how to ask for a refill'),
('refill_reminder','hi','UTILITY','नमस्ते {{1}}, क्लिनिक फार्मेसी से आपका ऑर्डर जल्द खत्म हो सकता है। इस संदेश का जवाब दें या क्लिनिक से संपर्क करें, हम आपके लिए रीफिल तैयार रखेंगे।',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Reminds the patient a pharmacy supply is running low and how to ask for a refill'),
('refill_visit_reminder','en','UTILITY','Hello {{1}}, your supply from the clinic pharmacy may be running low. Please visit the clinic in person and bring your papers. If you have questions, contact the clinic.',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Reminds the patient to visit with the prescription (no self-serve refill for this class)'),
('refill_visit_reminder','hi','UTILITY','नमस्ते {{1}}, क्लिनिक फार्मेसी से आपका ऑर्डर जल्द खत्म हो सकता है। कृपया अपने कागज़ात के साथ क्लिनिक आएं। कोई सवाल हो तो क्लिनिक से संपर्क करें।',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Reminds the patient to visit with the prescription (no self-serve refill for this class)'),
('refill_ready','en','UTILITY','Hello {{1}}, your refill from the clinic pharmacy is packed and ready for pickup. Please visit us when you can. If you have questions, contact the clinic.',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Tells the patient a requested refill is packed and ready for pickup'),
('refill_ready','hi','UTILITY','नमस्ते {{1}}, क्लिनिक फार्मेसी से आपकी रीफिल पैक हो गई है और लेने के लिए तैयार है। कृपया सुविधा से आकर ले जाएं। कोई सवाल हो तो क्लिनिक से संपर्क करें।',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Tells the patient a requested refill is packed and ready for pickup')
ON CONFLICT DO NOTHING;

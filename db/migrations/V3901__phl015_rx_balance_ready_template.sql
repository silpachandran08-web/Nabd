SET lock_timeout = '5s';
-- PHL-015: the "your balance is ready for pickup" message (purpose rx_balance_ready; COM-012 catalogue, UTILITY). One slot: the
-- patient's first name. No drug name, no quantity and no medical wording (COM-014 lint), no variable at the start or end of a body
-- (Meta rule). The hi, kn and te rows are MACHINE DRAFTS, unreviewed until a native-speaking reviewer signs them off in
-- frontend/packages/i18n/catalogue/review.json. Meta approval is an external action, like the rest of the catalogue.
INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, purpose) VALUES
('rx_balance_ready','en','UTILITY','Hello {{1}}, the rest of your order from the clinic pharmacy is now ready for pickup. Please visit us when you can. If you have questions, contact the clinic.',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Tells the patient the remaining part of a pharmacy order is ready for pickup'),
('rx_balance_ready','hi','UTILITY','नमस्ते {{1}}, क्लिनिक फार्मेसी से आपके ऑर्डर का बाकी हिस्सा अब लेने के लिए तैयार है। कृपया सुविधा से आकर ले जाएं। कोई सवाल हो तो क्लिनिक से संपर्क करें।',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Tells the patient the remaining part of a pharmacy order is ready for pickup'),
('rx_balance_ready','kn','UTILITY','ನಮಸ್ಕಾರ {{1}}, ಕ್ಲಿನಿಕ್ ಫಾರ್ಮಸಿಯಲ್ಲಿನ ನಿಮ್ಮ ಆರ್ಡರ್ನ ಉಳಿದ ಭಾಗ ಈಗ ತೆಗೆದುಕೊಳ್ಳಲು ಸಿದ್ಧವಾಗಿದೆ. ದಯವಿಟ್ಟು ಅನುಕೂಲವಾದಾಗ ಬನ್ನಿ. ಪ್ರಶ್ನೆಗಳಿದ್ದರೆ ಕ್ಲಿನಿಕ್ ಅನ್ನು ಸಂಪರ್ಕಿಸಿ.',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Tells the patient the remaining part of a pharmacy order is ready for pickup'),
('rx_balance_ready','te','UTILITY','నమస్కారం {{1}}, క్లినిక్ ఫార్మసీలో మీ ఆర్డర్ లోని మిగిలిన భాగం ఇప్పుడు తీసుకోవడానికి సిద్ధంగా ఉంది. దయచేసి వీలైనప్పుడు రండి. సందేహాలు ఉంటే క్లినిక్ ను సంప్రదించండి.',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Tells the patient the remaining part of a pharmacy order is ready for pickup')
ON CONFLICT DO NOTHING;

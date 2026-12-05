SET lock_timeout = '5s';
-- FEF-042: a patient can choose Hinglish (hi-Latn, Hindi in Latin script), Tamil, Malayalam or Bengali for their reminders. The language
-- is remembered per patient in patient_notification_preferences.language (set from the WhatsApp Settings menu or the preferences API) and
-- read by the send path, so the next reminder arrives in that language without asking again. The language code is not PHI.
ALTER TABLE patient_notification_preferences DROP CONSTRAINT IF EXISTS patient_notification_preferences_language_check;
ALTER TABLE patient_notification_preferences ADD CONSTRAINT patient_notification_preferences_language_check
  CHECK (language IS NULL OR language IN ('en', 'hi', 'ar', 'kn', 'te', 'hi-Latn', 'ta', 'ml', 'bn')) NOT VALID;
ALTER TABLE patient_notification_preferences VALIDATE CONSTRAINT patient_notification_preferences_language_check;

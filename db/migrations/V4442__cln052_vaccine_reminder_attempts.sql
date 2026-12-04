SET lock_timeout = '5s';
-- CLN-052 fix: a reminder blocked for lack of consent is retried under a fresh dedupe key (the blocked row is kept)
ALTER TABLE child_vaccine_doses ADD COLUMN IF NOT EXISTS reminder_attempts integer NOT NULL DEFAULT 0;

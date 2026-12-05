SET lock_timeout = '5s';
-- IDC-008: Core's send-time verdict "the patient this message is about is under 18" (a boolean, never the date of birth).
-- The send-time gate refuses marketing and recall-promo for true. Existing rows: false (no minor verdict was recorded).
ALTER TABLE outbound_messages ADD COLUMN subject_is_minor boolean NOT NULL DEFAULT false;

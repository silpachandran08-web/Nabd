SET lock_timeout = '5s';
-- CLN-053: paediatric measurements on the visit's vitals row. head_circumference_cm feeds the HC-for-age chart;
-- length_or_height records how the child was measured (lying = length, standing = height), needed to read the length/height charts.
ALTER TABLE vitals ADD COLUMN IF NOT EXISTS head_circumference_cm numeric(4,1) CHECK (head_circumference_cm IS NULL OR head_circumference_cm > 0);
ALTER TABLE vitals ADD COLUMN IF NOT EXISTS length_or_height text CHECK (length_or_height IS NULL OR length_or_height IN ('length', 'height'));

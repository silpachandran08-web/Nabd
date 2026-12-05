SET lock_timeout = '5s';
-- CLN-025: where a signed prescription is filled. dispense_here is decided at sign (hybrid: the line's drug is linked to an active
-- in-house item; in-house: every line; external: not set, the Rx is never routed) and is immutable after sign (no UPDATE path touches
-- it). routing_choice is the patient's recorded choice per Rx. counselled_by/at: the pharmacist's counselling sign-off, required
-- before an in-house worklist entry can be released (dispensed). Expand only.
ALTER TABLE prescriptions
  ADD COLUMN routing_choice      text CHECK (routing_choice IN ('clinic_pharmacy', 'patient_choice')),
  ADD COLUMN routing_recorded_by uuid REFERENCES staff (id),
  ADD COLUMN routing_recorded_at timestamptz;

ALTER TABLE prescription_items
  ADD COLUMN dispense_here boolean;

ALTER TABLE pharmacy_worklist_entries
  ADD COLUMN counselled_by uuid REFERENCES staff (id),
  ADD COLUMN counselled_at timestamptz;

-- The routing choice is the one thing recorded on a signed prescription after the fact (the patient decides at the counter or in chat),
-- so the V3930 "signed is final" guard also lets a change that touches only the three routing columns through. Content stays final.
CREATE OR REPLACE FUNCTION prescriptions_signed_is_final() RETURNS trigger AS $$
BEGIN
  IF OLD.status = 'signed' AND NOT sensitivity_only_change(to_jsonb(OLD) - 'routing_choice' - 'routing_recorded_by' - 'routing_recorded_at',
                                                           to_jsonb(NEW) - 'routing_choice' - 'routing_recorded_by' - 'routing_recorded_at') THEN
    RAISE EXCEPTION 'prescription is signed and cannot be modified'
      USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

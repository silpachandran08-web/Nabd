SET lock_timeout = '5s';
-- CLN-013: a doctor refers a patient to another department. One row ties the issued referral letter (clinical_documents,
-- doc_type 'referral') to the linked queue entry it created ('today') or to the desk's pending list ('later').
-- No booking row exists for 'later': a booking request is a slot-bound appointment and no slot is chosen at referral time;
-- the desk reads open 'later' referrals instead (booking_request_id stays NULL until a booking is made from it).
CREATE TABLE referrals (
  id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id           uuid NOT NULL REFERENCES tenants(id),
  patient_id          uuid NOT NULL,
  from_queue_entry_id uuid NOT NULL REFERENCES queue_entries(id),
  document_id         uuid NOT NULL REFERENCES clinical_documents(id),
  to_department_id    uuid NOT NULL,
  to_doctor_id        uuid,
  when_kind           text NOT NULL CHECK (when_kind IN ('today', 'later')),
  urgency             text NOT NULL CHECK (urgency IN ('routine', 'urgent')),
  reason              text NOT NULL,
  new_queue_entry_id  uuid REFERENCES queue_entries(id),
  booking_request_id  uuid,
  status              text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'arrived', 'seen', 'cancelled')),
  created_by          uuid NOT NULL,
  created_at          timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT fk_referrals_patient FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id) NOT VALID,
  CONSTRAINT fk_referrals_dept FOREIGN KEY (tenant_id, to_department_id) REFERENCES departments (tenant_id, id) NOT VALID,
  CONSTRAINT ck_referrals_today_has_entry CHECK ((when_kind = 'today') = (new_queue_entry_id IS NOT NULL)) NOT VALID
);
CREATE INDEX idx_referrals_from_entry ON referrals (tenant_id, from_queue_entry_id);
CREATE UNIQUE INDEX uq_referrals_new_entry ON referrals (tenant_id, new_queue_entry_id) WHERE new_queue_entry_id IS NOT NULL;
CREATE INDEX idx_referrals_open_later ON referrals (tenant_id, created_at) WHERE status = 'open' AND when_kind = 'later';
SELECT enforce_tenant_rls('referrals');

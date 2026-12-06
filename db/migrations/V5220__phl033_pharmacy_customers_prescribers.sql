SET lock_timeout = '5s';
-- PHL-033: a standalone pharmacy keeps (1) a light customer list and (2) a directory of local prescribers.
-- Customers are rows of the one patients table (registration_source 'pharmacy_customer'): name and phone are all the counter asks for,
--   so no date of birth or sex is collected; the NOT NULL columns carry the neutral value (dob 1900-01-01 flagged dob_year_only, gender 'other').
--   customer_consent_basis records the lawful basis the pharmacist stated after showing the privacy notice (also a data_processing consents row).
-- outside_prescribers: built from paper prescriptions (PHL-020) and editable; one row per registration number per clinic.
ALTER TABLE patients DROP CONSTRAINT patients_registration_source_chk;
ALTER TABLE patients ADD CONSTRAINT patients_registration_source_chk
  CHECK (registration_source IN ('desk','whatsapp','web','app','paper_import','pharmacy_customer')) NOT VALID;
ALTER TABLE patients ADD COLUMN customer_consent_basis text;
ALTER TABLE patients ADD CONSTRAINT patients_customer_consent_basis_chk
  CHECK (customer_consent_basis IS NULL OR customer_consent_basis IN ('consent', 'contract', 'legal_obligation')) NOT VALID;
ALTER TABLE patients VALIDATE CONSTRAINT patients_registration_source_chk;
ALTER TABLE patients VALIDATE CONSTRAINT patients_customer_consent_basis_chk;

CREATE TABLE outside_prescribers (
  id           uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id    uuid NOT NULL REFERENCES tenants (id),
  name         text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 120),
  reg_no       text NOT NULL CHECK (length(btrim(reg_no)) BETWEEN 1 AND 60),
  council      text CHECK (length(council) <= 120),
  clinic_name  text CHECK (length(clinic_name) <= 120),
  phone        text CHECK (length(phone) <= 20),
  seen_count   int NOT NULL DEFAULT 1,
  last_seen_at timestamptz NOT NULL DEFAULT now(),
  created_at   timestamptz NOT NULL DEFAULT now(),
  updated_at   timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, reg_no)
);
CREATE INDEX idx_outside_prescribers_recent ON outside_prescribers (tenant_id, last_seen_at DESC);
SELECT enforce_tenant_rls('outside_prescribers');

-- Directory from the paper prescriptions already recorded: the newest spelling of the name wins, the count is how many records carry the number.
INSERT INTO outside_prescribers (tenant_id, name, reg_no, seen_count, last_seen_at, created_at)
SELECT tenant_id, (array_agg(btrim(prescriber_name) ORDER BY created_at DESC))[1], upper(btrim(prescriber_reg_no)),
       count(*)::int, max(created_at), min(created_at)
FROM paper_prescriptions
GROUP BY tenant_id, upper(btrim(prescriber_reg_no))
ON CONFLICT (tenant_id, reg_no) DO NOTHING;

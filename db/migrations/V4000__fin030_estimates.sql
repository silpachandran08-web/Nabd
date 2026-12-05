SET lock_timeout = '5s';
-- FIN-030: priced treatment estimates the patient approves on WhatsApp. Expand-only and safe to re-run. Money is minor units.
-- An approved estimate is immutable (trigger below); an edit makes version n+1 and marks version n 'superseded'.

CREATE TABLE IF NOT EXISTS estimates (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  number         text NOT NULL,
  version        int  NOT NULL DEFAULT 1 CHECK (version >= 1),
  patient_id     uuid NOT NULL REFERENCES patients(id),
  visit_id       uuid,
  status         text NOT NULL DEFAULT 'draft' CHECK (status IN ('draft','sent','approved','partially_approved','expired','converted','superseded')),
  currency       char(3) NOT NULL,
  subtotal_minor bigint NOT NULL CHECK (subtotal_minor >= 0),
  tax_minor      bigint NOT NULL CHECK (tax_minor >= 0),
  total_minor    bigint NOT NULL CHECK (total_minor >= 0),
  valid_until    date NOT NULL,
  file_id        uuid,
  secure_link_id uuid,
  sent_at        timestamptz,
  approved_at    timestamptz,
  created_by     uuid REFERENCES staff(id),
  created_at     timestamptz NOT NULL DEFAULT now(),
  updated_at     timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT uq_estimates_number_version UNIQUE (tenant_id, number, version)
);
CREATE INDEX IF NOT EXISTS idx_estimates_patient ON estimates (tenant_id, patient_id, status);
SELECT enforce_tenant_rls('estimates');

CREATE TABLE IF NOT EXISTS estimate_items (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id          uuid NOT NULL REFERENCES tenants(id),
  estimate_id        uuid NOT NULL REFERENCES estimates(id),
  position           int  NOT NULL,
  charge_code        text NOT NULL,
  description        text NOT NULL,
  quantity           int  NOT NULL DEFAULT 1 CHECK (quantity > 0),
  net_minor          bigint NOT NULL CHECK (net_minor >= 0),
  tax                jsonb NOT NULL DEFAULT '[]'::jsonb,
  tax_minor          bigint NOT NULL CHECK (tax_minor >= 0),
  total_minor        bigint NOT NULL CHECK (total_minor >= 0),
  approved           boolean NOT NULL DEFAULT false,
  booking_request_id uuid,
  invoice_line_id    uuid,
  CONSTRAINT uq_estimate_items_pos UNIQUE (estimate_id, position)
);
CREATE INDEX IF NOT EXISTS idx_estimate_items_estimate ON estimate_items (tenant_id, estimate_id);
SELECT enforce_tenant_rls('estimate_items');

-- Approved content never changes. Only the status moves on (converted, superseded) and invoice_line_id is filled at checkout.
CREATE OR REPLACE FUNCTION estimates_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF OLD.status IN ('approved','partially_approved','converted') AND (
       NEW.subtotal_minor <> OLD.subtotal_minor OR NEW.tax_minor <> OLD.tax_minor OR NEW.total_minor <> OLD.total_minor
       OR NEW.patient_id <> OLD.patient_id OR NEW.number <> OLD.number OR NEW.version <> OLD.version
       OR NEW.approved_at IS DISTINCT FROM OLD.approved_at) THEN
    RAISE EXCEPTION 'estimate % v% is approved and cannot change', OLD.number, OLD.version USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS trg_estimates_immutable ON estimates;
CREATE TRIGGER trg_estimates_immutable BEFORE UPDATE ON estimates FOR EACH ROW EXECUTE FUNCTION estimates_immutable();

CREATE OR REPLACE FUNCTION estimate_items_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF (SELECT status FROM estimates WHERE id = OLD.estimate_id) IN ('approved','partially_approved','converted') AND (
       NEW.charge_code <> OLD.charge_code OR NEW.net_minor <> OLD.net_minor OR NEW.tax_minor <> OLD.tax_minor
       OR NEW.total_minor <> OLD.total_minor OR NEW.quantity <> OLD.quantity OR NEW.tax <> OLD.tax
       OR (OLD.approved AND NOT NEW.approved)) THEN
    RAISE EXCEPTION 'estimate item is on an approved estimate and cannot change' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS trg_estimate_items_immutable ON estimate_items;
CREATE TRIGGER trg_estimate_items_immutable BEFORE UPDATE ON estimate_items FOR EACH ROW EXECUTE FUNCTION estimate_items_immutable();

-- An approved item becomes one open treatment request for the desk to book (queue module owns it).
CREATE TABLE IF NOT EXISTS treatment_requests (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id        uuid NOT NULL REFERENCES tenants(id),
  patient_id       uuid NOT NULL REFERENCES patients(id),
  estimate_item_id uuid NOT NULL,
  charge_code      text NOT NULL,
  status           text NOT NULL DEFAULT 'open' CHECK (status IN ('open','booked','cancelled')),
  created_at       timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT uq_treatment_requests_item UNIQUE (tenant_id, estimate_item_id)
);
CREATE INDEX IF NOT EXISTS idx_treatment_requests_open ON treatment_requests (tenant_id, status, created_at);
SELECT enforce_tenant_rls('treatment_requests');

-- Estimate PDFs are stored files opened through a secure link (document_type 'document'); file purpose 'estimate'.
ALTER TABLE file_objects DROP CONSTRAINT IF EXISTS file_objects_purpose_check;
ALTER TABLE file_objects ADD CONSTRAINT file_objects_purpose_check
  CHECK (purpose IN ('outside_report', 'clinical_photo', 'xray', 'consent_form', 'claim_pack', 'signature', 'prescription', 'paper_rx', 'estimate')) NOT VALID;
ALTER TABLE file_objects VALIDATE CONSTRAINT file_objects_purpose_check;

-- Utility wording: estimate number and link only, no treatment name, no amounts, no patient detail. Hindi wording and Meta approval are Needs external action.
INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, purpose) VALUES
('estimate_ready','en','UTILITY','Hello {{1}}, your estimate {{2}} is ready. Open it here to review and approve: {{3}} Thank you.',ARRAY['Asha','EST-0012','https://nabd.example/l/abc']::text[],ARRAY['patient_first_name','token_number','secure_link']::text[],'Sends the patient the estimate number and a secure link to approve it'),
('estimate_ready','hi','UTILITY','नमस्ते {{1}}, आपका अनुमान {{2}} तैयार है। देखने और स्वीकृत करने के लिए इसे यहाँ खोलें: {{3}} धन्यवाद।',ARRAY['Asha','EST-0012','https://nabd.example/l/abc']::text[],ARRAY['patient_first_name','token_number','secure_link']::text[],'Sends the patient the estimate number and a secure link to approve it'),
('estimate_ready','kn','UTILITY','ನಮಸ್ಕಾರ {{1}}, ನಿಮ್ಮ ಅಂದಾಜು {{2}} ಸಿದ್ಧವಾಗಿದೆ. ಪರಿಶೀಲಿಸಿ ಅನುಮೋದಿಸಲು ಇಲ್ಲಿ ತೆರೆಯಿರಿ: {{3}} ಧನ್ಯವಾದಗಳು.',ARRAY['Asha','EST-0012','https://nabd.example/l/abc']::text[],ARRAY['patient_first_name','token_number','secure_link']::text[],'Sends the patient the estimate number and a secure link to approve it'),
('estimate_ready','te','UTILITY','నమస్కారం {{1}}, మీ అంచనా {{2}} సిద్ధంగా ఉంది. సమీక్షించి ఆమోదించడానికి ఇక్కడ తెరవండి: {{3}} ధన్యవాదాలు.',ARRAY['Asha','EST-0012','https://nabd.example/l/abc']::text[],ARRAY['patient_first_name','token_number','secure_link']::text[],'Sends the patient the estimate number and a secure link to approve it')
ON CONFLICT DO NOTHING;

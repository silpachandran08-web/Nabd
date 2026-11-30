SET lock_timeout = '5s';
-- FIN-021: refund to the original payment source (gateway_refunds) and optional no-show deposits (patient_advances).
-- Expand-only and safe to re-run. Money is minor units. The gateway call itself never runs inside a DB transaction (service code).

-- Money a patient paid ahead of a bill. A deposit is 'held' until checkout applies it, a cancel inside the window refunds it,
-- or a no-show forfeits it into a no-show fee invoice.
CREATE TABLE IF NOT EXISTS patient_advances (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id          uuid NOT NULL REFERENCES tenants(id),
  patient_id         uuid NOT NULL REFERENCES patients(id),
  source             text NOT NULL CHECK (source IN ('deposit', 'overpayment', 'package_credit', 'membership')),
  appointment_id     uuid,
  payment_intent_id  uuid REFERENCES payment_intents(id),
  provider           text,
  gateway_ref        text,
  amount_minor       bigint NOT NULL CHECK (amount_minor > 0),
  currency           char(3) NOT NULL,
  applied_minor      bigint NOT NULL DEFAULT 0,
  status             text NOT NULL DEFAULT 'held' CHECK (status IN ('held', 'applied', 'refunded', 'forfeited')),
  forfeit_invoice_id uuid REFERENCES invoices(id),
  created_at         timestamptz NOT NULL DEFAULT now(),
  updated_at         timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT patient_advances_applied CHECK (applied_minor BETWEEN 0 AND amount_minor)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_patient_advances_intent ON patient_advances (tenant_id, payment_intent_id);
CREATE INDEX IF NOT EXISTS idx_patient_advances_patient ON patient_advances (tenant_id, patient_id, status);
CREATE INDEX IF NOT EXISTS idx_patient_advances_appointment ON patient_advances (tenant_id, appointment_id);
SELECT enforce_tenant_rls('patient_advances');

-- One row per refund sent to the gateway: processing until the signed webhook says processed or failed. The negative
-- invoice payment is written only on processed. A deposit refund points at the advance instead of an invoice payment.
CREATE TABLE IF NOT EXISTS gateway_refunds (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id          uuid NOT NULL REFERENCES tenants(id),
  payment_id         uuid REFERENCES invoice_payments(id),
  advance_id         uuid REFERENCES patient_advances(id),
  refund_request_id  uuid REFERENCES refund_requests(id),
  provider           text NOT NULL,
  provider_refund_id text,
  amount_minor       bigint NOT NULL CHECK (amount_minor > 0),
  currency           char(3) NOT NULL,
  status             text NOT NULL DEFAULT 'processing' CHECK (status IN ('processing', 'processed', 'failed')),
  failure_reason     text CHECK (length(failure_reason) <= 200),
  requested_by       uuid REFERENCES staff(id),
  created_at         timestamptz NOT NULL DEFAULT now(),
  completed_at       timestamptz,
  CONSTRAINT gateway_refunds_one_source CHECK (num_nonnulls(payment_id, advance_id) = 1)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_gateway_refunds_provider_id ON gateway_refunds (tenant_id, provider_refund_id);
-- At most one live refund per deposit: a duplicate cancel event cannot refund twice.
CREATE UNIQUE INDEX IF NOT EXISTS uq_gateway_refunds_advance ON gateway_refunds (tenant_id, advance_id)
  WHERE advance_id IS NOT NULL AND status <> 'failed';
CREATE INDEX IF NOT EXISTS idx_gateway_refunds_request ON gateway_refunds (tenant_id, refund_request_id);
SELECT enforce_tenant_rls('gateway_refunds');

-- Same key list as V2930 plus the three deposit keys (default OFF: no row means no deposit).
ALTER TABLE clinic_policies DROP CONSTRAINT IF EXISTS clinic_policies_policy_key_check;
ALTER TABLE clinic_policies ADD CONSTRAINT clinic_policies_policy_key_check CHECK (policy_key IN (
  'cancellation_window_hours',
  'no_show_fee_amount',
  'reminder_hours_before',
  'refund_rule',
  'appointment_buffer_minutes',
  'session.idle_lock_minutes',
  'cash_variance_tolerance',
  'refund_owner_threshold',
  'follow_up_window_days',
  'discount_threshold_amount',
  'discount_threshold_percent',
  'print.default_paper.token_slip',
  'print.default_paper.rx',
  'print.default_paper.document',
  'print.default_paper.invoice',
  'print.default_paper.receipt',
  'booking_deposit_enabled',
  'booking_deposit_amount',
  'booking_deposit_applies_to'
)) NOT VALID;
ALTER TABLE clinic_policies VALIDATE CONSTRAINT clinic_policies_policy_key_check;

-- FIN-021: "your booking deposit was refunded" (purpose deposit_refunded; COM-012 catalogue, UTILITY). One slot: the patient's
-- first name. No amount, no visit reason, no variable at the start or end of a body (Meta rule). The hi, kn and te rows are
-- MACHINE DRAFTS, unreviewed until a native-speaking reviewer signs them off in frontend/packages/i18n/catalogue/review.json.
INSERT INTO template_catalogue (key, language, category, body, example_values, slot_types, purpose) VALUES
('deposit_refunded','en','UTILITY','Hello {{1}}, your appointment was cancelled in time, so we have refunded your booking deposit to your original payment method. It may take a few days to show. If you have questions, contact the clinic.',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Tells the patient the booking deposit was refunded after a timely cancellation'),
('deposit_refunded','hi','UTILITY','नमस्ते {{1}}, आपकी अपॉइंटमेंट समय पर रद्द हुई, इसलिए हमने आपकी बुकिंग जमा राशि आपके मूल भुगतान माध्यम में वापस कर दी है। इसे दिखने में कुछ दिन लग सकते हैं। कोई सवाल हो तो क्लिनिक से संपर्क करें।',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Tells the patient the booking deposit was refunded after a timely cancellation'),
('deposit_refunded','kn','UTILITY','ನಮಸ್ಕಾರ {{1}}, ನಿಮ್ಮ ಅಪಾಯಿಂಟ್ಮೆಂಟ್ ಸಮಯಕ್ಕೆ ರದ್ದಾಗಿದೆ, ಆದ್ದರಿಂದ ನಿಮ್ಮ ಬುಕಿಂಗ್ ಠೇವಣಿಯನ್ನು ನಿಮ್ಮ ಮೂಲ ಪಾವತಿ ವಿಧಾನಕ್ಕೆ ಹಿಂತಿರುಗಿಸಿದ್ದೇವೆ. ಕಾಣಿಸಲು ಕೆಲವು ದಿನಗಳು ಬೇಕಾಗಬಹುದು. ಪ್ರಶ್ನೆಗಳಿದ್ದರೆ ಕ್ಲಿನಿಕ್ ಅನ್ನು ಸಂಪರ್ಕಿಸಿ.',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Tells the patient the booking deposit was refunded after a timely cancellation'),
('deposit_refunded','te','UTILITY','నమస్కారం {{1}}, మీ అపాయింట్మెంట్ సమయానికి రద్దు అయింది, కాబట్టి మీ బుకింగ్ డిపాజిట్ ను మీ అసలు చెల్లింపు పద్ధతికి తిరిగి ఇచ్చాము. కనిపించడానికి కొన్ని రోజులు పట్టవచ్చు. సందేహాలు ఉంటే క్లినిక్ ను సంప్రదించండి.',ARRAY['Asha']::text[],ARRAY['patient_first_name']::text[],'Tells the patient the booking deposit was refunded after a timely cancellation')
ON CONFLICT DO NOTHING;

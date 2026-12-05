SET lock_timeout = '5s';
-- COM-029: email through the Comms Gateway. A template is a short notice plus a secure link, never the document (PHI rule, T-179);
-- tenant_id NULL = the Nabd-shared template, a clinic row is its own. Rows are PHI-linted when saved and again at send.
CREATE TABLE email_templates (
  id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id  uuid,
  key        text NOT NULL,
  language   text NOT NULL,
  subject    text NOT NULL CHECK (btrim(subject) <> '' AND length(subject) <= 200),
  body_html  text NOT NULL,
  body_text  text NOT NULL,
  version    int NOT NULL DEFAULT 1,
  status     text NOT NULL DEFAULT 'active' CHECK (status IN ('active','suspended')),
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_email_templates_key ON email_templates (COALESCE(tenant_id, '00000000-0000-0000-0000-000000000000'::uuid), key, language);
ALTER TABLE email_templates ENABLE ROW LEVEL SECURITY;
ALTER TABLE email_templates FORCE ROW LEVEL SECURITY;
CREATE POLICY email_template_read ON email_templates FOR SELECT
  USING (tenant_id IS NULL OR tenant_id = current_setting('app.tenant_id', true)::uuid);
CREATE POLICY email_template_write ON email_templates FOR ALL
  USING (tenant_id = current_setting('app.tenant_id', true)::uuid)
  WITH CHECK (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- An address that bounced hard, complained or unsubscribed: the same for every clinic, so no tenant and no RLS (like sms_numbers).
-- Only the keyed FieldCrypto hash of the lower-cased address is stored, never the address.
CREATE TABLE email_suppressions (
  address_hash bytea PRIMARY KEY,
  reason       text NOT NULL CHECK (reason IN ('hard_bounce','complaint','unsubscribe')),
  at           timestamptz NOT NULL DEFAULT now()
);

-- A bounce report names the provider's message id, not the tenant: the processor finds the row with app.dlr_lookup = 'on' (see V26).
CREATE POLICY dlr_lookup_email ON outbound_messages FOR SELECT
  USING (channel = 'email' AND current_setting('app.dlr_lookup', true) = 'on');

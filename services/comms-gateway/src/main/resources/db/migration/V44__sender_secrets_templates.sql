SET lock_timeout = '5s';
-- COM-017: the sealed business token (AES-256-GCM, key from comms.secret-key) lives here, addressed by sender_accounts.access_token_ref.
-- shortcut: a sealed table stands in for the cloud secret manager; swap SenderTokenVault's two methods when it exists (runbook comms-sender-token-rotation).
CREATE TABLE sender_secrets (
  ref               text PRIMARY KEY,
  sender_account_id uuid NOT NULL REFERENCES sender_accounts (id),
  sealed            bytea NOT NULL,
  created_at        timestamptz NOT NULL DEFAULT now(),
  rotated_at        timestamptz
);
ALTER TABLE sender_secrets ENABLE ROW LEVEL SECURITY;
ALTER TABLE sender_secrets FORCE ROW LEVEL SECURITY;
-- no tenant policy on purpose: a clinic never reads a sealed token, only the onboarding service (sender_admin) does
CREATE POLICY sender_admin ON sender_secrets FOR ALL
  USING (current_setting('app.sender_admin', true) = 'on') WITH CHECK (current_setting('app.sender_admin', true) = 'on');

-- The catalogue templates Core sent with the signup, submitted to the clinic's own WABA (retried until each is accepted).
CREATE TABLE sender_template_submissions (
  sender_account_id uuid NOT NULL REFERENCES sender_accounts (id),
  tenant_id         uuid NOT NULL,
  name              text NOT NULL,
  language          text NOT NULL,
  category          text NOT NULL,
  body_text         text NOT NULL,
  status            text NOT NULL DEFAULT 'queued' CHECK (status IN ('queued','submitted','failed')),
  meta_template_id  text,
  submitted_at      timestamptz,
  PRIMARY KEY (sender_account_id, name, language)
);
ALTER TABLE sender_template_submissions ENABLE ROW LEVEL SECURITY;
ALTER TABLE sender_template_submissions FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_all ON sender_template_submissions FOR ALL
  USING (tenant_id = current_setting('app.tenant_id', true)::uuid) WITH CHECK (tenant_id = current_setting('app.tenant_id', true)::uuid);
CREATE POLICY sender_admin ON sender_template_submissions FOR ALL
  USING (current_setting('app.sender_admin', true) = 'on') WITH CHECK (current_setting('app.sender_admin', true) = 'on');

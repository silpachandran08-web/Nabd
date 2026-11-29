SET lock_timeout = '5s';
-- COM-017: a clinic connects its own WhatsApp number (Meta Embedded Signup). Onboarding state on the TENANT sender row.
ALTER TABLE sender_accounts
  ADD COLUMN verification_status    text,           -- Meta code_verification_status of the number
  ADD COLUMN display_name_status    text,           -- Meta name_status (APPROVED, PENDING_REVIEW, DECLINED, ...)
  ADD COLUMN onboarding_step        text CHECK (onboarding_step IN ('token_stored','registered','subscribed','templates_submitted')),
  ADD COLUMN onboarding_started_at  timestamptz,
  ADD COLUMN activated_at           timestamptz,
  ADD COLUMN activated_published_at timestamptz,    -- NULL while comms.sender.activated.v1 is still to be published
  ADD COLUMN entitlement_checked_at timestamptz,    -- when Core last confirmed own_whatsapp_number
  ADD COLUMN templates_submitted    integer NOT NULL DEFAULT 0;
-- one live own number per clinic (a disabled row, e.g. a failed attempt, frees the slot)
CREATE UNIQUE INDEX uq_sender_one_tenant_number ON sender_accounts (tenant_id) WHERE kind = 'TENANT' AND status <> 'disabled';
-- A webhook names only its phone_number_id: the router reads that one sender row (SELECT only, same GUC pattern as phone_routes in V5).
CREATE POLICY sender_route_lookup ON sender_accounts FOR SELECT USING (current_setting('app.route_lookup', true) = 'on');

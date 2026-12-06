SET lock_timeout = '5s';
-- ADM-053: tagged click-to-WhatsApp links. A link is a wa.me deep link whose prefilled text is only the short tag ("CMP-IG-Oct"); no patient data is stored or embedded.
-- The tag is the booking source of everyone who books after tapping it: appointments.source_tag (set when the Edge routes the booking) and
-- queue_entries.source/source_tag ('campaign' + the tag, set when the visit is checked in). The sources report groups by both. promo_code is kept as the
-- clinic typed it; the discount it maps to is a billing rule (not decided here, see DECISIONS_PENDING).
CREATE TABLE campaign_links (
  id          uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id   uuid NOT NULL REFERENCES tenants(id),
  channel     text NOT NULL,
  tag         text NOT NULL,
  promo_code  text,
  url         text NOT NULL,
  created_by  uuid REFERENCES staff(id),
  created_at  timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE campaign_links ADD CONSTRAINT campaign_links_channel_chk CHECK (channel IN ('instagram','tiktok','snapchat','other')) NOT VALID;
ALTER TABLE campaign_links ADD CONSTRAINT campaign_links_tag_chk CHECK (tag ~ '^[A-Za-z0-9][A-Za-z0-9-]{1,23}$') NOT VALID;
ALTER TABLE campaign_links ADD CONSTRAINT campaign_links_promo_chk CHECK (promo_code IS NULL OR promo_code ~ '^[A-Za-z0-9]{3,20}$') NOT VALID;
-- one tag per clinic, whatever its case
CREATE UNIQUE INDEX uq_campaign_links_tag ON campaign_links (tenant_id, lower(tag));
SELECT enforce_tenant_rls('campaign_links');

ALTER TABLE appointments ADD COLUMN source_tag text;
ALTER TABLE queue_entries ADD COLUMN source_tag text;
ALTER TABLE queue_entries DROP CONSTRAINT IF EXISTS queue_entries_source_check;
ALTER TABLE queue_entries ADD CONSTRAINT queue_entries_source_check CHECK (source IN
  ('walk_in', 'referral', 'online', 'social_media', 'returning', 'other', 'internal_transfer', 'abdm_scan_share', 'campaign')) NOT VALID;
ALTER TABLE queue_entries ADD CONSTRAINT queue_entries_source_tag_chk CHECK (source_tag IS NULL OR source = 'campaign') NOT VALID;
SELECT nabd_adopt_definer_functions();

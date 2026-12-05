SET lock_timeout = '5s';
-- COM-056: the post-visit thank-you with the clinic's Google review link. engagement_settings is the clinic's one row (no row = no link
-- set, nothing is sent; defaults 120 minutes delay, 6 month cap, gating off). Gating is a later tenant option: it cannot be on without
-- the owner's acknowledgement of the disclosed risk (CHECK below, and 422 RISK_NOT_ACKNOWLEDGED in the API). review_requests holds one
-- row per completed visit that was asked for (unique per encounter, so a redelivered visit.completed finds it); sent_at is the time the
-- request was scheduled to go out, and the 6 month cap counts these rows. No rating, no sentiment, no free text.
CREATE TABLE engagement_settings (
  tenant_id              uuid PRIMARY KEY REFERENCES tenants(id),
  google_review_url      text CHECK (google_review_url IS NULL OR (google_review_url ~ '^https://' AND length(google_review_url) <= 500)),
  review_delay_min       integer NOT NULL DEFAULT 120 CHECK (review_delay_min BETWEEN 0 AND 10080),
  review_cap_months      integer NOT NULL DEFAULT 6 CHECK (review_cap_months BETWEEN 1 AND 24),
  review_gating_enabled  boolean NOT NULL DEFAULT false,
  gating_ack_by          uuid REFERENCES staff(id),
  gating_ack_at          timestamptz,
  updated_by             uuid REFERENCES staff(id),
  updated_at             timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT engagement_settings_gating_ack CHECK (NOT review_gating_enabled OR gating_ack_at IS NOT NULL)
);
SELECT enforce_tenant_rls('engagement_settings');

CREATE TABLE review_requests (
  id            uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id     uuid NOT NULL REFERENCES tenants(id),
  patient_id    uuid NOT NULL,
  encounter_id  uuid NOT NULL,
  request_id    uuid,
  sent_at       timestamptz NOT NULL,
  status        text NOT NULL DEFAULT 'requested' CHECK (status IN ('requested')),
  created_at    timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT review_requests_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE UNIQUE INDEX uq_review_requests_encounter ON review_requests (tenant_id, encounter_id);
CREATE INDEX idx_review_requests_patient_sent ON review_requests (tenant_id, patient_id, sent_at DESC);
SELECT enforce_tenant_rls('review_requests');
SELECT nabd_adopt_definer_functions();

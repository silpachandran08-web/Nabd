SET lock_timeout = '5s';
-- CLN-016: the clinic's clinical routing keywords, pushed by Core when the owner/CSO saves them (Core owns the rules; the Gateway sees the
-- message text, so it does the matching and says which rule fired on comms.inbound.received.v1). Plain word lists, no model inference.
CREATE TABLE clinical_routing_rules (
  tenant_id        uuid PRIMARY KEY,
  keywords         text[] NOT NULL DEFAULT '{}',
  urgent_keywords  text[] NOT NULL DEFAULT '{}',
  updated_at       timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE clinical_routing_rules ENABLE ROW LEVEL SECURITY;
ALTER TABLE clinical_routing_rules FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON clinical_routing_rules
  USING (tenant_id = current_setting('app.tenant_id', true)::uuid)
  WITH CHECK (tenant_id = current_setting('app.tenant_id', true)::uuid);

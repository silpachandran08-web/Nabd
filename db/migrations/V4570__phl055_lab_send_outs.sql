SET lock_timeout = '5s';
-- PHL-055: tests the clinic's lab does not run are sent to a partner (reference) lab under a manifest and tracked to the result.
-- lab_partner_labs: the clinic's register of partner labs. tat_minutes: the partner's turnaround, transit included (a send-out
-- later than this is overdue). cost_list: {"<test code>": amount} what the partner charges the clinic (margin = patient price - cost).
-- linked_tenant_ref: set when the partner is itself a Nabd lab tenant; the electronic mirror runs through the exchange
-- (not built here), so the column only records the link.
CREATE TABLE lab_partner_labs (
  id                uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id         uuid NOT NULL REFERENCES tenants (id),
  name              text NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
  accreditation     text CHECK (length(accreditation) <= 120),
  contact           text CHECK (length(contact) <= 200),
  linked_tenant_ref text CHECK (length(linked_tenant_ref) <= 64),
  tat_minutes       int NOT NULL CHECK (tat_minutes BETWEEN 1 AND 43200),
  cost_list         jsonb NOT NULL DEFAULT '{}'::jsonb,
  active            boolean NOT NULL DEFAULT true,
  created_at        timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, name)
);
SELECT enforce_tenant_rls('lab_partner_labs');

-- lab_send_outs: one manifest to one partner. Created = dispatched (samples go in_transit). status moves to 'partial' when some
-- lines have results and 'completed' when all have; 'cancelled' is not offered yet.
CREATE TABLE lab_send_outs (
  id             uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id      uuid NOT NULL REFERENCES tenants (id),
  partner_lab_id uuid NOT NULL,
  status         text NOT NULL DEFAULT 'dispatched' CHECK (status IN ('dispatched', 'partial', 'completed')),
  dispatched_at  timestamptz NOT NULL DEFAULT now(),
  dispatched_by  uuid REFERENCES staff (id),
  due_at         timestamptz NOT NULL,
  completed_at   timestamptz,
  FOREIGN KEY (tenant_id, partner_lab_id) REFERENCES lab_partner_labs (tenant_id, id),
  UNIQUE (tenant_id, id),
  CHECK ((status = 'completed') = (completed_at IS NOT NULL))
);
CREATE INDEX idx_lab_send_outs_open ON lab_send_outs (tenant_id, status, due_at);
SELECT enforce_tenant_rls('lab_send_outs');

-- lab_send_out_lines: one row per test (order item) of a sample on the manifest. partner_ref: the partner's own reference.
-- cost: the partner's price at dispatch, copied from cost_list (null when the list has no price for the test).
-- result_document_id: the uploaded partner PDF (opaque id of the document store, no foreign key).
CREATE TABLE lab_send_out_lines (
  id                 uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id          uuid NOT NULL REFERENCES tenants (id),
  send_out_id        uuid NOT NULL,
  sample_id          uuid NOT NULL REFERENCES lab_samples (id),
  order_item_id      uuid NOT NULL REFERENCES lab_order_items (id),
  partner_ref        text CHECK (length(partner_ref) <= 64),
  cost               numeric(12,2) CHECK (cost >= 0),
  status             text NOT NULL DEFAULT 'in_transit' CHECK (status IN ('in_transit', 'resulted')),
  result_document_id uuid,
  resulted_at        timestamptz,
  FOREIGN KEY (tenant_id, send_out_id) REFERENCES lab_send_outs (tenant_id, id),
  UNIQUE (tenant_id, order_item_id) -- a test is sent out once
);
CREATE INDEX idx_lab_send_out_lines_send_out ON lab_send_out_lines (tenant_id, send_out_id);
CREATE INDEX idx_lab_send_out_lines_sample ON lab_send_out_lines (tenant_id, sample_id);
SELECT enforce_tenant_rls('lab_send_out_lines');

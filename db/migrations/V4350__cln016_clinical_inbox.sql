SET lock_timeout = '5s';
-- CLN-016: the nurse's clinical inbox. Core keeps one item per clinical WhatsApp conversation (an id into the Comms Gateway, never message
-- text), the rule that put it there, its SLA and who answered. clinical_inbox_rules holds the clinic's routing keywords and SLA defaults
-- (CSO-reviewed content: no value is seeded here, the lists start empty). One OPEN item per conversation: a redelivered event finds it.
CREATE TABLE clinical_inbox_items (
  id                uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id         uuid NOT NULL REFERENCES tenants (id),
  patient_id        uuid,
  conversation_ref  uuid NOT NULL,
  routed_by_rule    text NOT NULL CHECK (routed_by_rule IN ('bot_button', 'urgent_keyword', 'keyword', 'reception_forward')),
  priority          text NOT NULL DEFAULT 'routine' CHECK (priority IN ('routine', 'urgent')),
  status            text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'answered', 'forwarded', 'closed')),
  sla_due_at        timestamptz NOT NULL,
  sla_breached_at   timestamptz,
  assigned_to       uuid REFERENCES staff (id),
  answered_by       uuid REFERENCES staff (id),
  answered_at       timestamptz,
  answered_template_id uuid,
  forwarded_to      uuid REFERENCES staff (id),
  forwarded_at      timestamptz,
  forwarded_task_id uuid,
  created_at        timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
CREATE UNIQUE INDEX uq_clinical_inbox_open_conversation ON clinical_inbox_items (tenant_id, conversation_ref) WHERE status = 'open';
CREATE INDEX idx_clinical_inbox_status_sla ON clinical_inbox_items (tenant_id, status, sla_due_at);
SELECT enforce_tenant_rls('clinical_inbox_items');

CREATE TABLE clinical_inbox_rules (
  tenant_id            uuid PRIMARY KEY REFERENCES tenants (id),
  keywords             text[] NOT NULL DEFAULT '{}' CHECK (cardinality(keywords) <= 100),
  urgent_keywords      text[] NOT NULL DEFAULT '{}' CHECK (cardinality(urgent_keywords) <= 100),
  post_procedure_days  int NOT NULL DEFAULT 0 CHECK (post_procedure_days BETWEEN 0 AND 60),
  sla_minutes          int NOT NULL DEFAULT 120 CHECK (sla_minutes BETWEEN 5 AND 1440),
  urgent_sla_minutes   int NOT NULL DEFAULT 15 CHECK (urgent_sla_minutes BETWEEN 5 AND 240),
  updated_by           uuid REFERENCES staff (id),
  updated_at           timestamptz NOT NULL DEFAULT now()
);
SELECT enforce_tenant_rls('clinical_inbox_rules');
SELECT nabd_adopt_definer_functions();

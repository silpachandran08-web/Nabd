SET lock_timeout = '5s';
-- COM-046: a "Not well" check-in reply is a nurse-inbox item with no chat thread: conversation_ref becomes optional and the item
-- names the check-in (source_ref) and the visit (encounter_id) instead. One item per check-in. Existing rows are unchanged.
ALTER TABLE clinical_inbox_items
  ALTER COLUMN conversation_ref DROP NOT NULL,
  ADD COLUMN source_ref uuid,
  ADD COLUMN encounter_id uuid,
  ADD CONSTRAINT clinical_inbox_items_origin CHECK (conversation_ref IS NOT NULL OR source_ref IS NOT NULL) NOT VALID;
ALTER TABLE clinical_inbox_items VALIDATE CONSTRAINT clinical_inbox_items_origin;
-- migration-lint: allow MIG-001 clinical_inbox_items holds a few rows per clinic and CONCURRENTLY cannot run in the Flyway transaction
CREATE UNIQUE INDEX uq_clinical_inbox_source ON clinical_inbox_items (tenant_id, source_ref) WHERE source_ref IS NOT NULL;

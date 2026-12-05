SET lock_timeout = '5s';
-- CLN-055 (ORTH-01/02): a doctor's sign-off of an X-ray (visit_media, CLN-054) keeps a short finding beside who and when; and the
-- immobilisation (cast, splint, sling, brace) a patient wears, with the planned removal date that feeds the cast-removal-due list.
-- Both are clinical records: never deleted here; a removal only stamps removed_on.
ALTER TABLE visit_media ADD COLUMN IF NOT EXISTS review_finding text;
ALTER TABLE visit_media DROP CONSTRAINT IF EXISTS visit_media_finding_len;
ALTER TABLE visit_media ADD CONSTRAINT visit_media_finding_len CHECK (review_finding IS NULL OR length(review_finding) <= 500) NOT VALID;
ALTER TABLE visit_media VALIDATE CONSTRAINT visit_media_finding_len;

CREATE TABLE IF NOT EXISTS immobilisations (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  patient_id     uuid NOT NULL,
  queue_entry_id uuid NOT NULL REFERENCES queue_entries(id),
  site           text NOT NULL CHECK (length(site) BETWEEN 1 AND 100),
  side           text NOT NULL CHECK (side IN ('left', 'right', 'both', 'not_applicable')),
  kind           text NOT NULL CHECK (kind IN ('cast', 'splint', 'sling', 'brace', 'other')),
  mechanism      text CHECK (length(mechanism) <= 200),
  classification text CHECK (length(classification) <= 200),
  applied_on     date NOT NULL,
  removal_due_on date NOT NULL,
  removed_on     date,
  recorded_by    uuid NOT NULL REFERENCES staff(id),
  recorded_at    timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT immobilisations_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id),
  CONSTRAINT immobilisations_dates CHECK (removal_due_on >= applied_on AND (removed_on IS NULL OR removed_on >= applied_on))
);
CREATE INDEX IF NOT EXISTS idx_immobilisations_due ON immobilisations (tenant_id, removal_due_on) WHERE removed_on IS NULL;
SELECT enforce_tenant_rls('immobilisations');

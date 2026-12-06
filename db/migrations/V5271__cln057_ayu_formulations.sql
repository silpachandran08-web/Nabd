SET lock_timeout = '5s';
-- CLN-057 (AYU-03): the clinic's own list of classical formulations a herbal Rx line is picked from. Clinic-editable; no starter
-- rows are shipped (the classical names, references and forms are clinical content for the clinic's Ayurveda doctor / AYUSH reviewer to enter).
-- A herbal line stores a name snapshot, so renaming or deactivating a formulation never changes a signed prescription. Non-PHI.
CREATE TABLE ayu_formulations (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id     uuid NOT NULL REFERENCES tenants (id),
  name          text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 120),
  classical_ref text CHECK (classical_ref IS NULL OR length(classical_ref) <= 200),
  form          text NOT NULL CHECK (length(btrim(form)) BETWEEN 1 AND 40),
  active        boolean NOT NULL DEFAULT true,
  created_by    uuid NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now(),
  updated_at    timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_ayu_formulations_name ON ayu_formulations (tenant_id, lower(btrim(name)));
SELECT enforce_tenant_rls('ayu_formulations');

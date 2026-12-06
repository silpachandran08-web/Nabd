SET lock_timeout = '5s';
-- IDC-037 (CONS s2.3): a doctor is one Practitioner per region, whatever number of facilities employ her, and her council registrations are
-- verified once. A facility's staff row points at the Practitioner (public.staff.practitioner_ref = practitioners.id); the verified state is
-- shown to every facility that points at it. name_key is a keyed hash of the normalised name (LinkKeys, domain PRACTITIONER_NAME): a second
-- facility may only attach to a registration somebody else already holds when the name matches, and the name itself is never stored here.
-- tenant_id columns are plain uuids (no foreign key by design, as in V2).
CREATE TABLE identity.practitioners (
  id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  region     text NOT NULL CHECK (region ~ '^[A-Z]{2}$'),
  name_key   text NOT NULL CHECK (name_key ~ '^[0-9a-f]{64}$'),
  created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE identity.practitioner_registrations (
  id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  practitioner_id     uuid NOT NULL REFERENCES identity.practitioners(id),
  region              text NOT NULL CHECK (region ~ '^[A-Z]{2}$'),
  registry            text NOT NULL CHECK (registry IN ('NMC', 'STATE_MC', 'HPR', 'DHA', 'DOH_AD', 'MOHAP', 'SCFHS', 'QCHP', 'UNSPECIFIED')),
  number              text NOT NULL CHECK (number ~ '^[A-Za-z0-9][A-Za-z0-9@._/ -]{0,59}$'),
  specialty           text CHECK (specialty IS NULL OR length(specialty) BETWEEN 1 AND 80),
  valid_from          date,
  valid_until         date,
  status              text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'verified', 'rejected')),
  verification_method text CHECK (verification_method IN ('REGISTRY_API', 'DOCUMENT_REVIEW')),
  verified_at         timestamptz,
  verified_by         uuid,
  note                text CHECK (note IS NULL OR length(note) <= 200),
  document_ref        uuid,
  created_by_tenant   uuid NOT NULL,
  created_at          timestamptz NOT NULL DEFAULT now(),
  CHECK ((status = 'verified') = (verification_method IS NOT NULL AND verified_at IS NOT NULL)),
  CHECK (valid_until IS NULL OR valid_from IS NULL OR valid_until >= valid_from)
);
-- UNSPECIFIED is the placeholder of a backfilled staff number whose registry is not known yet: it holds nothing and is never unique
CREATE UNIQUE INDEX uq_practitioner_registrations_number ON identity.practitioner_registrations (region, registry, lower(number)) WHERE registry <> 'UNSPECIFIED';
CREATE INDEX idx_practitioner_registrations_practitioner ON identity.practitioner_registrations (practitioner_id);
CREATE INDEX idx_practitioner_registrations_status ON identity.practitioner_registrations (region, status, created_at);

SET lock_timeout = '5s';
-- IDC-029: who can see records across departments (doc 07 section 6.1). Owned by the exchange module (the policy decision point).
-- RLS: enforce_tenant_rls (PLT-021) is single-tenant USING + WITH CHECK; it replaces the visible-tenant list the spec text names (ADR-07).
-- No row in facility_access_policies means the platform defaults below (the PEP reads them as such), so no per-tenant backfill is needed.

CREATE TABLE IF NOT EXISTS facility_access_policies (
  tenant_id                uuid PRIMARY KEY REFERENCES tenants(id),
  visibility_mode          text NOT NULL DEFAULT 'SAME_DEPT_PLUS_REFERRED'
                           CHECK (visibility_mode IN ('ALL_DEPARTMENTS', 'SAME_DEPT_PLUS_REFERRED', 'CARE_TEAM_ONLY')),
  doctor_own_patients_default boolean NOT NULL DEFAULT true,
  break_glass_roles        text[] NOT NULL DEFAULT ARRAY['owner']::text[],
  break_glass_minutes      int NOT NULL DEFAULT 30 CHECK (break_glass_minutes BETWEEN 5 AND 120),
  exchange_approver_fallback text NOT NULL DEFAULT 'owner',
  approval_sla_minutes     int NOT NULL DEFAULT 1440 CHECK (approval_sla_minutes BETWEEN 15 AND 10080),
  policy_version           bigint NOT NULL DEFAULT 1,
  -- the last step-up assertion ids (jti) that changed this policy: one token is good for one change (StepUpVerifier.requireFor)
  step_up_ids              uuid[] NOT NULL DEFAULT '{}',
  updated_by               uuid,
  updated_at               timestamptz NOT NULL DEFAULT now()
);
SELECT enforce_tenant_rls('facility_access_policies');

CREATE TABLE IF NOT EXISTS department_visibility_overrides (
  id                   uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id            uuid NOT NULL REFERENCES tenants(id),
  viewer_department_id uuid NOT NULL REFERENCES departments(id),
  source_department_id uuid NOT NULL REFERENCES departments(id),
  effect               text NOT NULL CHECK (effect IN ('allow', 'deny')),
  CHECK (viewer_department_id <> source_department_id),
  UNIQUE (tenant_id, viewer_department_id, source_department_id)
);
SELECT enforce_tenant_rls('department_visibility_overrides');

-- viewers: who may read a record of the category beyond the platform floor (care team). Only a tightening is storable.
CREATE TABLE IF NOT EXISTS sensitive_category_rules (
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  category       text NOT NULL CHECK (category IN ('mental_health', 'hiv_sti', 'reproductive', 'substance_use', 'genetic', 'sexual_violence')),
  viewers        text NOT NULL DEFAULT 'care_team' CHECK (viewers IN ('care_team', 'author_only')),
  department_ids uuid[] NOT NULL DEFAULT '{}',
  PRIMARY KEY (tenant_id, category)
);
SELECT enforce_tenant_rls('sensitive_category_rules');

-- encounter_id is the first leg's queue_entries.id (V43). The tenant of the encounter is checked by the writer (queue_entries has no (tenant_id, id) key).
CREATE TABLE IF NOT EXISTS care_team_members (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  encounter_id uuid NOT NULL REFERENCES queue_entries(id),
  staff_id     uuid NOT NULL REFERENCES staff(id),
  role         text NOT NULL CHECK (char_length(role) BETWEEN 1 AND 40),
  added_by     uuid,
  created_at   timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, encounter_id, staff_id)
);
SELECT enforce_tenant_rls('care_team_members');
-- migration-lint: allow MIG-001 care_team_members is created in this migration and is empty
CREATE INDEX IF NOT EXISTS idx_care_team_staff ON care_team_members (tenant_id, staff_id);

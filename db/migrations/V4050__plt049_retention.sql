SET lock_timeout = '5s';
-- PLT-049: retention clocks per data class and market, with legal holds. Re-runnable.
-- NEEDS LEGAL CHECK: the PLT-049 spec states only two periods (app logs 1 year; security logs at least 180 days, CERT-In). Every other
-- period is either NULL (not stated anywhere: the job never acts on it) or copied from an earlier story's spec and marked below. A row is
-- executed only when confirmed_at is set, and only the DPO's / counsel's confirmation sets it (never an API: clinics cannot shorten or edit).

CREATE TABLE IF NOT EXISTS retention_policies (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  market           text NOT NULL CHECK (market IN ('IN', 'AE', 'SA', 'QA')),
  data_class       text NOT NULL CHECK (data_class IN ('clinical_opd', 'clinical_inpatient', 'invoices', 'messages', 'marketing_leads', 'audit_log', 'app_log', 'security_log')),
  retention_period interval,
  trigger_event    text NOT NULL CHECK (trigger_event IN ('last_visit', 'creation', 'account_closure')),
  action           text NOT NULL CHECK (action IN ('delete', 'anonymise', 'archive')),
  legal_basis      text NOT NULL,
  floor_period     interval,
  version          int NOT NULL DEFAULT 1,
  needs_legal_check boolean NOT NULL DEFAULT true,
  confirmed_at     timestamptz,
  UNIQUE (market, data_class),
  -- no custom retention below the legal floor, whoever writes the row
  CONSTRAINT retention_policies_floor CHECK (retention_period IS NULL OR floor_period IS NULL OR retention_period >= floor_period),
  CONSTRAINT retention_policies_confirmed CHECK (confirmed_at IS NULL OR retention_period IS NOT NULL)
);

INSERT INTO retention_policies (market, data_class, retention_period, trigger_event, action, legal_basis, floor_period, needs_legal_check)
SELECT m.market, c.data_class, NULL::interval, c.trigger_event, c.action, 'NEEDS LEGAL CHECK: period not stated; pending DPO and counsel', NULL::interval, true
  FROM (VALUES ('IN'), ('AE'), ('SA'), ('QA')) AS m(market)
  CROSS JOIN (VALUES ('clinical_opd', 'last_visit', 'anonymise'), ('clinical_inpatient', 'last_visit', 'anonymise'), ('invoices', 'creation', 'archive'),
                     ('messages', 'creation', 'delete'), ('marketing_leads', 'creation', 'delete'), ('audit_log', 'creation', 'archive'),
                     ('app_log', 'creation', 'delete'), ('security_log', 'creation', 'delete')) AS c(data_class, trigger_event, action)
ON CONFLICT (market, data_class) DO NOTHING;

-- AE, SA and QA stay placeholders (KSA and Qatar pending counsel; platform-owned rules, FRD DPO-05A). India:
UPDATE retention_policies SET retention_period = interval '3 years', floor_period = interval '3 years', needs_legal_check = true,
       legal_basis = 'IMC Regulations: medical records kept at least 3 years (PLT-048 spec); period set to that floor. NEEDS LEGAL CHECK by the DPO before confirmation'
 WHERE market = 'IN' AND data_class = 'clinical_opd' AND retention_period IS NULL;
UPDATE retention_policies SET retention_period = interval '24 months', needs_legal_check = true,
       legal_basis = 'Existing OPS-013 default (app.purge.messages-months = 24), which already says its jurisdiction value needs DPO confirmation. NEEDS LEGAL CHECK'
 WHERE market = 'IN' AND data_class = 'messages' AND retention_period IS NULL;
UPDATE retention_policies SET retention_period = interval '1 year', needs_legal_check = false,
       legal_basis = 'PLT-049 spec: application logs are kept 1 year (infrastructure log retention; no database rows)'
 WHERE market = 'IN' AND data_class = 'app_log' AND retention_period IS NULL;
UPDATE retention_policies SET floor_period = interval '180 days',
       legal_basis = 'CERT-In directions: security logs kept at least 180 days (PLT-049 spec). Period above the floor NEEDS LEGAL CHECK (spec does not state it)'
 WHERE market = 'IN' AND data_class = 'security_log' AND floor_period IS NULL;
UPDATE retention_policies SET legal_basis = 'Online and archive periods live in data_retention_policies (OPS-068), approved by the DPO. NEEDS LEGAL CHECK'
 WHERE data_class = 'audit_log' AND retention_period IS NULL;

DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    REVOKE ALL ON retention_policies FROM nabd_app;
    GRANT SELECT ON retention_policies TO nabd_app;
  END IF;
END $$;

-- Per-patient clocks (IDC-024 reconciled here): when the clinical clock started (last activity), when it runs out, and where the
-- 48 h notice stands. Derived data: recomputed every night; holds no identity beyond the patient id.
CREATE TABLE IF NOT EXISTS retention_clocks (
  tenant_id        uuid NOT NULL REFERENCES tenants(id),
  patient_id       uuid NOT NULL,
  data_class       text NOT NULL CHECK (data_class IN ('clinical_opd')),
  last_activity_at timestamptz NOT NULL,
  due_at           timestamptz NOT NULL,
  status           text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'notified')),
  request_id       uuid REFERENCES dsr_requests(id),
  notice_sent_at   timestamptz,
  last_error       text,
  PRIMARY KEY (tenant_id, patient_id, data_class),
  CONSTRAINT retention_clocks_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patients (tenant_id, id)
);
SELECT enforce_tenant_rls('retention_clocks');

CREATE TABLE IF NOT EXISTS retention_runs (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  run_at       timestamptz NOT NULL,
  deleted      int NOT NULL DEFAULT 0,
  anonymised   int NOT NULL DEFAULT 0,
  skipped_hold int NOT NULL DEFAULT 0,
  errors       int NOT NULL DEFAULT 0,
  notices      int NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_retention_runs_tenant ON retention_runs (tenant_id, run_at DESC);
SELECT enforce_tenant_rls('retention_runs');

-- Legal holds (table from V3890): the reason for a release, and the step-up that authorised the placing (good for one hold).
ALTER TABLE legal_holds
  ADD COLUMN IF NOT EXISTS release_reason text CHECK (char_length(release_reason) <= 500),
  ADD COLUMN IF NOT EXISTS step_up_id uuid;
-- migration-lint: allow MIG-001 legal_holds was created this sprint (V3890) and holds no production rows, so the index build is cheap
CREATE UNIQUE INDEX IF NOT EXISTS uq_legal_holds_step_up ON legal_holds (step_up_id) WHERE step_up_id IS NOT NULL;

-- A retention-started anonymisation reuses the PLT-048 saga (notice, hold re-check, per-module steps, verification); the origin says
-- there was no owner step-up for it. 'owner' rows are unchanged.
ALTER TABLE dsr_requests ADD COLUMN IF NOT EXISTS erasure_origin text NOT NULL DEFAULT 'owner' CHECK (erasure_origin IN ('owner', 'retention'));

-- The OPS-013 message purge is cross-tenant; it must never delete a message under a legal hold (patient, case or whole clinic).
CREATE OR REPLACE FUNCTION purge_whatsapp_messages(p_months int, p_batch int) RETURNS int
LANGUAGE sql SECURITY DEFINER SET search_path = public SET lock_timeout = '1s'
AS $$
  WITH d AS (
    DELETE FROM whatsapp_messages WHERE id IN (
      SELECT m.id FROM whatsapp_messages m
       WHERE m.created_at < now() - make_interval(months => p_months)
         AND NOT EXISTS (SELECT 1 FROM legal_holds h WHERE h.tenant_id = m.tenant_id AND h.released_at IS NULL
                          AND (h.scope = 'tenant' OR (h.patient_id IS NOT NULL AND h.patient_id = m.patient_id)))
       LIMIT p_batch FOR UPDATE OF m SKIP LOCKED)
    RETURNING 1)
  SELECT count(*)::int FROM d
$$;
SELECT nabd_adopt_definer_functions();

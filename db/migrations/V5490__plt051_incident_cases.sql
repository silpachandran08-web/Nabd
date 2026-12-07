SET lock_timeout = '5s';
-- PLT-051: privacy / security incident cases run by the DPO inside the CERT-In (6 h) and DPDP Board (72 h) clocks.
-- Platform tables (no tenant_id column, like master.maintenance_windows): a case spans clinics, and clinics never read it.
-- No PHI: summary and notes are redacted before they are stored (TicketPhiRedactor) and detail jsonb holds ids, codes and counts only.
CREATE TABLE master.incident_cases (
  id                        uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  region                    text NOT NULL CHECK (region IN ('IN', 'SA', 'AE', 'QA')),
  severity                  text NOT NULL CHECK (severity IN ('low', 'medium', 'high', 'critical')),
  category                  text NOT NULL CHECK (category ~ '^[a-z][a-z0-9_]{2,39}$'),
  summary                   text NOT NULL CHECK (char_length(summary) BETWEEN 1 AND 1000),
  detected_at               timestamptz NOT NULL,
  declared_by               uuid REFERENCES master.operators(id),
  source                    text NOT NULL DEFAULT 'operator' CHECK (source IN ('operator', 'alert')),
  affected_tenant_ids       uuid[] NOT NULL DEFAULT '{}',
  affected_records_estimate int CHECK (affected_records_estimate IS NULL OR affected_records_estimate >= 0),
  status                    text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'contained', 'notified', 'closed')),
  cert_in_due_at            timestamptz,
  dpdp_due_at               timestamptz,
  market_clocks             jsonb NOT NULL DEFAULT '{}'::jsonb,
  drill                     boolean NOT NULL DEFAULT false,
  root_cause                text CHECK (root_cause IS NULL OR char_length(root_cause) <= 2000),
  closed_at                 timestamptz,
  created_at                timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT incident_cases_closed_has_cause CHECK ((status = 'closed') = (closed_at IS NOT NULL AND root_cause IS NOT NULL))
);
CREATE INDEX idx_incident_cases_detected ON master.incident_cases (detected_at DESC);
CREATE INDEX idx_incident_cases_open ON master.incident_cases (category) WHERE status <> 'closed';

-- Append-only timeline and notification log: kind note | status | page | notification.
CREATE TABLE master.incident_events (
  id      bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  case_id uuid NOT NULL REFERENCES master.incident_cases(id),
  at      timestamptz NOT NULL DEFAULT now(),
  actor   uuid REFERENCES master.operators(id),
  kind    text NOT NULL CHECK (kind IN ('note', 'status', 'page', 'notification')),
  detail  jsonb NOT NULL DEFAULT '{}'::jsonb
);
CREATE INDEX idx_incident_events_case ON master.incident_events (case_id, id);
SELECT nabd_adopt_definer_functions();

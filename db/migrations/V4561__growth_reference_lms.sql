SET lock_timeout = '5s';
-- CLN-053: growth reference data. growth_reference_lms and the milestone content tables are Nabd-defined regional reference data (no
-- tenant_id, no RLS, SELECT-only for nabd_app). Their content is clinical: it ships ONLY through the versioned import (WHO 2006 / WHO 2007 /
-- IAP 2015 LMS tables, signed off by the CSO). This migration seeds NO rows, so no child gets a z-score or a milestone checklist until a
-- reference is loaded (see DECISIONS_PENDING, CLN-053). The z-score is ((X/M)^L - 1) / (L*S) (L = 0: ln(X/M) / S), computed in Core.
CREATE TABLE growth_reference_lms (
  standard   text    NOT NULL CHECK (standard IN ('WHO2006', 'WHO2007', 'IAP2015')),
  indicator  text    NOT NULL CHECK (indicator IN ('wfa', 'lhfa', 'wfl', 'bmi', 'hcfa')),
  sex        text    NOT NULL CHECK (sex IN ('male', 'female')),
  age_days   int     CHECK (age_days IS NULL OR age_days >= 0),
  length_cm  numeric(4,1) CHECK (length_cm IS NULL OR length_cm > 0),
  l          numeric NOT NULL,
  m          numeric NOT NULL CHECK (m > 0),
  s          numeric NOT NULL CHECK (s > 0),
  CHECK ((age_days IS NULL) <> (length_cm IS NULL)),
  CHECK ((indicator = 'wfl') = (length_cm IS NOT NULL))
);
CREATE UNIQUE INDEX growth_reference_lms_key ON growth_reference_lms (standard, indicator, sex, COALESCE(age_days, -1), COALESCE(length_cm, -1));

CREATE TABLE milestone_content_versions (
  version      int PRIMARY KEY CHECK (version > 0),
  activated_at timestamptz
);
CREATE TABLE milestone_content_items (
  version      int  NOT NULL REFERENCES milestone_content_versions (version),
  age_band     text NOT NULL CHECK (age_band ~ '^[A-Za-z0-9_.-]{1,20}$'),
  code         text NOT NULL CHECK (code ~ '^[A-Za-z0-9_.-]{1,40}$'),
  label        jsonb NOT NULL CHECK (jsonb_typeof(label) = 'object' AND label ? 'en'),
  min_age_days int  NOT NULL CHECK (min_age_days >= 0),
  max_age_days int  NOT NULL CHECK (max_age_days >= min_age_days),
  PRIMARY KEY (version, age_band, code)
);
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON growth_reference_lms, milestone_content_versions, milestone_content_items FROM nabd_app;
    GRANT SELECT ON growth_reference_lms, milestone_content_versions, milestone_content_items TO nabd_app;
  END IF;
END $$;

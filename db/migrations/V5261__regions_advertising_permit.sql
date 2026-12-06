SET lock_timeout = '5s';
-- COM-059 gate (OPS-061): which regions need an advertising-permit acknowledgement for the referral programme is region data, not a code switch.
ALTER TABLE regions ADD COLUMN IF NOT EXISTS advertising_permit_required boolean NOT NULL DEFAULT false;
UPDATE regions SET advertising_permit_required = true WHERE code = 'SA';

SET lock_timeout = '5s';
-- IDC-027 AC3: the policy decision behind a clinical read. policy_version is the deployed bundle version (VERSION+hash, shown in
-- /actuator/info), decision is permit or deny, policy_ids are the @id of the policies that determined it. All NULL for reads that
-- no policy engine decided (patients module, operator and patient-link rows). Not part of the batch hash (same as outcome/device_family):
-- rows are append-only by trigger, so they cannot change afterwards either way.
ALTER TABLE phi_read_log ADD COLUMN policy_version text, ADD COLUMN decision text, ADD COLUMN policy_ids text[];
ALTER TABLE phi_read_log ADD CONSTRAINT phi_read_log_decision_check CHECK (decision IS NULL OR decision IN ('permit', 'deny')) NOT VALID;
ALTER TABLE phi_read_log VALIDATE CONSTRAINT phi_read_log_decision_check;
ALTER TABLE phi_read_log ADD CONSTRAINT phi_read_log_policy_version_check CHECK (policy_version IS NULL OR length(policy_version) <= 64) NOT VALID;
ALTER TABLE phi_read_log VALIDATE CONSTRAINT phi_read_log_policy_version_check;

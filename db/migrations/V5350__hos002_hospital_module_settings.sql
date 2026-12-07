SET lock_timeout = '5s';
-- HOS-002: per facility, each hospital module is off, native (Nabd tables are the record) or partner (an external HIS/RIS/PACS is the record).
-- No row = off. partner_connection_id has no foreign key yet: the integrations catalogue table (HOS-003) does not exist; the service only
-- stores the id. version counts mode changes; the audit_log row of each change keeps old mode, new mode, actor and reason.
CREATE TABLE hospital_module_settings (
  id                    uuid PRIMARY KEY DEFAULT uuid_v7(),
  tenant_id             uuid NOT NULL REFERENCES tenants(id),
  module                text NOT NULL,
  mode                  text NOT NULL DEFAULT 'off',
  partner_connection_id uuid,
  version               int  NOT NULL DEFAULT 1,
  updated_by            uuid REFERENCES staff(id),
  updated_at            timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE hospital_module_settings ADD CONSTRAINT hospital_module_settings_module_chk
  CHECK (module IN ('ipd','ot','er','radiology','bloodbank','cssd','dietary','stores','mrd','roster','ambulance')) NOT VALID;
ALTER TABLE hospital_module_settings ADD CONSTRAINT hospital_module_settings_mode_chk
  CHECK (mode IN ('off','native','partner')) NOT VALID;
ALTER TABLE hospital_module_settings ADD CONSTRAINT hospital_module_settings_partner_chk
  CHECK ((mode = 'partner') = (partner_connection_id IS NOT NULL)) NOT VALID;
ALTER TABLE hospital_module_settings ADD CONSTRAINT uq_hospital_module_settings UNIQUE (tenant_id, module);
SELECT enforce_tenant_rls('hospital_module_settings');
SELECT nabd_adopt_definer_functions();

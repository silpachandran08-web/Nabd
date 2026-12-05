SET lock_timeout = '5s';
-- FIN-014: per-clinic automation switches for dues. Both default off: auto_remind_days NULL = no automatic reminder,
-- otherwise remind a patient whose oldest open invoice is at least that old, at most once per that many days.
-- last_leakage_digest_day keeps the owner's leakage digest to one per clinic day.
CREATE TABLE dues_settings (
  tenant_id                uuid PRIMARY KEY REFERENCES tenants(id),
  auto_remind_days         int CHECK (auto_remind_days BETWEEN 1 AND 90),
  leakage_digest_enabled   boolean NOT NULL DEFAULT false,
  last_leakage_digest_day  date,
  updated_by               uuid REFERENCES staff(id),
  updated_at               timestamptz NOT NULL DEFAULT now()
);
SELECT enforce_tenant_rls('dues_settings');

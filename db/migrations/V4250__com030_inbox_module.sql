SET lock_timeout = '5s';
-- COM-030: the inbox permission module (view = read the WhatsApp inbox, edit = reply/assign/hand over/note). No new tables.
-- The built-in Owner role cannot be edited through the API, so an existing clinic's Owner would never reach the inbox: give it
-- the inbox module (as V3780 did for insurance), one audit row per changed role. Other roles are granted in the role editor.
DO $$
DECLARE
  t record;
  r record;
BEGIN
  FOR t IN SELECT id FROM tenants LOOP
    PERFORM set_config('app.tenant_id', t.id::text, true);
    PERFORM set_config('app.visible_tenant_ids', t.id::text, true);
    FOR r IN
      UPDATE roles ro
         SET grants = ro.grants || '[{"module":"inbox","view":true,"create":true,"edit":true,"delete":true,"approve":true,"refundDiscount":true,"export":true,"breakGlass":false}]'::jsonb
       WHERE ro.tenant_id = t.id AND ro.built_in
         AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements(ro.grants) g WHERE g->>'module' = 'inbox')
      RETURNING ro.id
    LOOP
      INSERT INTO audit_log (tenant_id, actor_type, actor_id, actor_name, actor_role, action, entity_type, entity_id, before, after)
      VALUES (t.id, 'system', NULL, 'System', 'System', 'role.owner_inbox_grant_added', 'role', r.id,
              '{"inbox": null}'::jsonb, '{"inbox": "all", "source": "COM-030"}'::jsonb);
    END LOOP;
  END LOOP;
  PERFORM set_config('app.tenant_id', '', true);
  PERFORM set_config('app.visible_tenant_ids', '', true);
END $$;

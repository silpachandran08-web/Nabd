package com.nabd.hms.platform.provisioning;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** PLT-062: master.provisioning_command_log, the cell's idempotency record for Control Plane commands (V3840). */
@Repository
class CellCommandLog {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };

    /** The row of a command that already completed: what it was answered and what it left for later steps. */
    record Entry(String step, UUID tenantId, String requestHash, Map<String, Object> state, Map<String, Object> result) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    CellCommandLog(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** True when this call now holds the key. A concurrent holder makes the insert wait for its commit, then lose (false). */
    boolean claim(UUID key, String step, UUID tenantId, String requestHash) {
        return jdbc.update("INSERT INTO master.provisioning_command_log (idempotency_key, step, tenant_id, request_hash) VALUES (?,?,?,?) " +
                "ON CONFLICT (idempotency_key) DO NOTHING", key, step, tenantId, requestHash) == 1;
    }

    void complete(UUID key, Map<String, Object> state, Map<String, Object> result) {
        jdbc.update("UPDATE master.provisioning_command_log SET state = ?::jsonb, result = ?::jsonb WHERE idempotency_key = ?",
                json.writeValueAsString(state), json.writeValueAsString(result), key);
    }

    Optional<Entry> find(UUID key) {
        return jdbc.query("SELECT step, tenant_id, request_hash, state::text, result::text FROM master.provisioning_command_log WHERE idempotency_key = ?",
                (rs, i) -> new Entry(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3),
                        json.readValue(rs.getString(4), MAP), json.readValue(rs.getString(5), MAP)), key).stream().findFirst();
    }

    /** The create_tenant record of this clinic that has not been compensated (null when it was never created here, or was undone). */
    Optional<Entry> liveCreate(UUID tenantId) {
        return jdbc.query("SELECT step, tenant_id, request_hash, state::text, result::text FROM master.provisioning_command_log " +
                        "WHERE tenant_id = ? AND step = 'create_tenant' AND NOT jsonb_exists(state, 'compensated') AND result <> '{}'::jsonb ORDER BY created_at DESC LIMIT 1",
                (rs, i) -> new Entry(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3),
                        json.readValue(rs.getString(4), MAP), json.readValue(rs.getString(5), MAP)), tenantId).stream().findFirst();
    }

    void markCreateCompensated(UUID tenantId) {
        jdbc.update("UPDATE master.provisioning_command_log SET state = state || '{\"compensated\": true}'::jsonb WHERE tenant_id = ? AND step = 'create_tenant'", tenantId);
    }

    /** The saga steps this clinic completed, in the order they ran (feeds organization.tenant.provisioned.v1). */
    List<String> completedSteps(UUID tenantId) {
        return jdbc.queryForList("SELECT step FROM (SELECT step, min(created_at) AS first_at FROM master.provisioning_command_log " +
                "WHERE tenant_id = ? AND result <> '{}'::jsonb AND step IN ('create_tenant','seed_presets','invite_owner','copy_config','go_live') GROUP BY step) s ORDER BY first_at", String.class, tenantId);
    }
}

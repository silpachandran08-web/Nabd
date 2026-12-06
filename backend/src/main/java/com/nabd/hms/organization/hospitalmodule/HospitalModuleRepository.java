package com.nabd.hms.organization.hospitalmodule;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** HOS-002: hospital_module_settings (tenant RLS; the tenant is bound by the caller's transaction). */
@Repository
class HospitalModuleRepository {

    record Row(UUID id, String module, String mode, UUID partnerConnectionId, int version) {
    }

    private final JdbcTemplate jdbc;

    HospitalModuleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Row map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getString("module"), rs.getString("mode"),
                rs.getObject("partner_connection_id", UUID.class), rs.getInt("version"));
    }

    List<Row> all() {
        return jdbc.query("SELECT id, module, mode, partner_connection_id, version FROM hospital_module_settings", HospitalModuleRepository::map);
    }

    Optional<Row> find(String module) {
        return jdbc.query("SELECT id, module, mode, partner_connection_id, version FROM hospital_module_settings WHERE module = ?",
                HospitalModuleRepository::map, module).stream().findFirst();
    }

    /** Creates the off baseline (version 0) if absent, then locks the row so two owners cannot change a module at once. */
    Row lockOrCreate(UUID tenantId, String module) {
        jdbc.update("INSERT INTO hospital_module_settings (tenant_id, module, mode, version) VALUES (?,?,'off',0) ON CONFLICT (tenant_id, module) DO NOTHING",
                tenantId, module);
        return jdbc.query("SELECT id, module, mode, partner_connection_id, version FROM hospital_module_settings WHERE module = ? FOR UPDATE",
                HospitalModuleRepository::map, module).get(0);
    }

    int update(UUID id, String mode, UUID partnerConnectionId, UUID staffId, Instant at) {
        return jdbc.queryForObject("UPDATE hospital_module_settings SET mode = ?, partner_connection_id = ?, version = version + 1, "
                + "updated_by = ?, updated_at = ? WHERE id = ? RETURNING version", Integer.class, mode, partnerConnectionId, staffId,
                java.sql.Timestamp.from(at), id);
    }
}

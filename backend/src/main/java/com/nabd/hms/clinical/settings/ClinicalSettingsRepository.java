package com.nabd.hms.clinical.settings;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

/** CLN-011: one clinical_settings row per level; doctorId null = the clinic level. */
@Repository
class ClinicalSettingsRepository {

    record Row(UUID id, String settingsJson) {
    }

    private final JdbcTemplate jdbc;

    ClinicalSettingsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Row> find(UUID tenantId, UUID doctorId) {
        String sql = "SELECT id, settings::text AS s FROM clinical_settings WHERE tenant_id = ? AND "
                + (doctorId == null ? "doctor_id IS NULL" : "doctor_id = ?");
        Object[] args = doctorId == null ? new Object[]{tenantId} : new Object[]{tenantId, doctorId};
        return jdbc.query(sql, (rs, i) -> new Row(UUID.fromString(rs.getString("id")), rs.getString("s")), args).stream().findFirst();
    }

    /** Upsert on the (tenant, level) unique index; returns the row id. */
    UUID save(UUID tenantId, UUID doctorId, String settingsJson, UUID updatedBy) {
        return jdbc.queryForObject("INSERT INTO clinical_settings (id, tenant_id, doctor_id, settings, updated_by) VALUES (?,?,?,?::jsonb,?) "
                        + "ON CONFLICT (tenant_id, coalesce(doctor_id, '00000000-0000-0000-0000-000000000000'::uuid)) "
                        + "DO UPDATE SET settings = EXCLUDED.settings, updated_by = EXCLUDED.updated_by, updated_at = now() RETURNING id",
                UUID.class, UUID.randomUUID(), tenantId, doctorId, settingsJson, updatedBy);
    }
}

package com.nabd.hms.clinical.templates;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-011: smart phrases visible to a doctor = their own personal phrases plus the clinic's. */
@Repository
class SmartPhraseRepository {

    record PhraseRow(UUID id, String code, String text, String scope) {
    }

    private static final RowMapper<PhraseRow> MAPPER = (rs, i) -> new PhraseRow(
            UUID.fromString(rs.getString("id")), rs.getString("code"), rs.getString("text"), rs.getString("scope"));

    private final JdbcTemplate jdbc;

    SmartPhraseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Personal first, then clinic; by code within each. */
    List<PhraseRow> visible(UUID tenantId, UUID doctorId) {
        return jdbc.query("SELECT id, code, text, scope FROM smart_phrases WHERE tenant_id = ? AND (doctor_id = ? OR scope = 'clinic') " +
                "ORDER BY scope = 'clinic', code", MAPPER, tenantId, doctorId);
    }

    /** ownerId null = the clinic's phrase. */
    Optional<PhraseRow> find(UUID tenantId, UUID ownerId, String code) {
        return ownerId == null
                ? jdbc.query("SELECT id, code, text, scope FROM smart_phrases WHERE tenant_id = ? AND doctor_id IS NULL AND code = ?",
                        MAPPER, tenantId, code).stream().findFirst()
                : jdbc.query("SELECT id, code, text, scope FROM smart_phrases WHERE tenant_id = ? AND doctor_id = ? AND code = ?",
                        MAPPER, tenantId, ownerId, code).stream().findFirst();
    }

    int count(UUID tenantId, UUID ownerId) {
        Integer n = ownerId == null
                ? jdbc.queryForObject("SELECT count(*) FROM smart_phrases WHERE tenant_id = ? AND doctor_id IS NULL", Integer.class, tenantId)
                : jdbc.queryForObject("SELECT count(*) FROM smart_phrases WHERE tenant_id = ? AND doctor_id = ?", Integer.class, tenantId, ownerId);
        return n == null ? 0 : n;
    }

    /** False when a concurrent first write of the same code won the race (uq_smart_phrases_code); the caller then updates. */
    boolean insert(UUID id, UUID tenantId, UUID ownerId, String scope, String code, String text, UUID updatedBy) {
        return jdbc.update("INSERT INTO smart_phrases (id, tenant_id, doctor_id, scope, code, text, updated_by) VALUES (?,?,?,?,?,?,?) " +
                        "ON CONFLICT (tenant_id, coalesce(doctor_id, '00000000-0000-0000-0000-000000000000'::uuid), code) DO NOTHING",
                id, tenantId, ownerId, scope, code, text, updatedBy) == 1;
    }

    void updateText(UUID tenantId, UUID id, String text, UUID updatedBy) {
        jdbc.update("UPDATE smart_phrases SET text = ?, updated_by = ?, updated_at = now() WHERE tenant_id = ? AND id = ?",
                text, updatedBy, tenantId, id);
    }
}

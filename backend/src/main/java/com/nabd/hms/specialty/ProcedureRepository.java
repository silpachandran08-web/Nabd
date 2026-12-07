package com.nabd.hms.specialty;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-048: procedure_catalogue and procedure_sessions. */
@Repository
class ProcedureRepository {

    @io.swagger.v3.oas.annotations.media.Schema(name = "ProcedureItem")
    record Item(UUID id, String profileCode, String name, String chargeCode, String kind, String sessionFieldSetId, String preCare,
                String postCare, String fluenceLimitsJson, boolean active) {
    }

    private static final String ITEM = "SELECT id, profile_code, name, charge_code, kind, session_field_set_id, pre_care, post_care, "
            + "fluence_limits::text, active FROM procedure_catalogue ";

    private final JdbcTemplate jdbc;

    ProcedureRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Item item(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Item(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                rs.getString(7), rs.getString(8), rs.getString(9), rs.getBoolean(10));
    }

    List<Item> items(UUID tenantId, String profileCode) {
        return jdbc.query(ITEM + "WHERE tenant_id = ? AND profile_code = ? AND active ORDER BY name", ProcedureRepository::item, tenantId, profileCode);
    }

    Optional<Item> item(UUID tenantId, UUID id) {
        return jdbc.query(ITEM + "WHERE tenant_id = ? AND id = ?", ProcedureRepository::item, tenantId, id).stream().findFirst();
    }

    /** Insert or update by (profile, name): saving the same item twice is one item. Returns the id and whether it was new. */
    UUID upsert(UUID tenantId, String profileCode, String name, String chargeCode, String kind, String setId, String preCare, String postCare,
                String fluenceLimitsJson, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO procedure_catalogue (tenant_id, profile_code, name, charge_code, kind, session_field_set_id, "
                + "pre_care, post_care, fluence_limits, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?) "
                + "ON CONFLICT (tenant_id, profile_code, name) DO UPDATE SET charge_code = EXCLUDED.charge_code, kind = EXCLUDED.kind, "
                + "session_field_set_id = EXCLUDED.session_field_set_id, pre_care = EXCLUDED.pre_care, post_care = EXCLUDED.post_care, "
                + "fluence_limits = EXCLUDED.fluence_limits, active = true, updated_at = now() RETURNING id",
                UUID.class, tenantId, profileCode, name, chargeCode, kind, setId, preCare, postCare, fluenceLimitsJson, staffId);
    }

    boolean photoBelongsTo(UUID tenantId, UUID photoId, UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM clinical_photos WHERE tenant_id = ? AND id = ? AND patient_id = ?)",
                Boolean.class, tenantId, photoId, patientId));
    }

    UUID insertSession(UUID tenantId, UUID patientId, UUID queueEntryId, UUID procedureId, UUID orderId, UUID packageItemId, String settingsJson,
                       int reactionGrade, String fitzpatrick, String warningReason, UUID photoId, LocalDate nextDueOn, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO procedure_sessions (tenant_id, patient_id, queue_entry_id, procedure_id, procedure_order_id, "
                + "package_instance_item_id, settings, reaction_grade, fitzpatrick, warning_reason, photo_id, next_due_on, performed_by) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?) RETURNING id",
                UUID.class, tenantId, patientId, queueEntryId, procedureId, orderId, packageItemId, settingsJson, reactionGrade, fitzpatrick,
                warningReason, photoId, nextDueOn == null ? null : java.sql.Date.valueOf(nextDueOn), staffId);
    }

    record SessionRow(UUID id, UUID procedureId, String procedureName, String settingsJson, int reactionGrade, String fitzpatrick,
                      String warningReason, LocalDate nextDueOn, java.time.Instant performedAt) {
    }

    List<SessionRow> sessions(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT s.id, s.procedure_id, c.name, s.settings::text, s.reaction_grade, s.fitzpatrick, s.warning_reason, s.next_due_on, "
                + "s.performed_at FROM procedure_sessions s JOIN procedure_catalogue c ON c.id = s.procedure_id AND c.tenant_id = s.tenant_id "
                + "WHERE s.tenant_id = ? AND s.patient_id = ? ORDER BY s.performed_at DESC LIMIT 200",
                (rs, i) -> new SessionRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), rs.getInt(5),
                        rs.getString(6), rs.getString(7), rs.getDate(8) == null ? null : rs.getDate(8).toLocalDate(), rs.getTimestamp(9).toInstant()),
                tenantId, patientId);
    }

    record PostCareRow(UUID patientId, UUID queueEntryId, String name, String postCare) {
    }

    Optional<PostCareRow> postCare(UUID tenantId, UUID sessionId) {
        return jdbc.query("SELECT s.patient_id, s.queue_entry_id, c.name, c.post_care FROM procedure_sessions s JOIN procedure_catalogue c "
                + "ON c.id = s.procedure_id AND c.tenant_id = s.tenant_id WHERE s.tenant_id = ? AND s.id = ?",
                (rs, i) -> new PostCareRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4)),
                tenantId, sessionId).stream().findFirst();
    }
}

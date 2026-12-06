package com.nabd.hms.specialty;

import com.nabd.hms.specialty.api.AyuFormulations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-057: the clinic's formulation list and panchakarma blocks. Every query names the tenant (the RLS policy is the second guard). */
@Repository
class AyuRepository {

    record BlockRow(UUID id, UUID patientId, UUID queueEntryId, UUID packageItemId, String name, int totalDays, LocalDate startDate,
                    String status, LocalDate nextReminderOn) {
    }

    record DayRow(int dayNo, boolean attended, String therapistNote, Instant markedAt) {
    }

    private final JdbcTemplate jdbc;

    AyuRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- formulations ----------------------------------------------------------------------------------------------------

    Optional<AyuFormulations.Formulation> find(UUID tenantId, UUID id) {
        return jdbc.query("SELECT id, name, classical_ref, form, active FROM ayu_formulations WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new AyuFormulations.Formulation(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("classical_ref"), rs.getString("form"),
                        rs.getBoolean("active")), tenantId, id).stream().findFirst();
    }

    List<AyuFormulations.Formulation> formulations(UUID tenantId, boolean includeInactive) {
        return jdbc.query("SELECT id, name, classical_ref, form, active FROM ayu_formulations WHERE tenant_id = ? AND (active OR ?) ORDER BY lower(name), id",
                (rs, i) -> new AyuFormulations.Formulation(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("classical_ref"), rs.getString("form"),
                        rs.getBoolean("active")), tenantId, includeInactive);
    }

    boolean nameTaken(UUID tenantId, String name, UUID exceptId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ayu_formulations WHERE tenant_id = ? AND lower(btrim(name)) = lower(btrim(?)) AND (?::uuid IS NULL OR id <> ?::uuid))",
                Boolean.class, tenantId, name, exceptId, exceptId));
    }

    UUID insertFormulation(UUID tenantId, String name, String classicalRef, String form, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO ayu_formulations (tenant_id, name, classical_ref, form, created_by) VALUES (?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, name, classicalRef, form, staffId);
    }

    void updateFormulation(UUID tenantId, UUID id, String name, String classicalRef, String form, boolean active) {
        jdbc.update("UPDATE ayu_formulations SET name = ?, classical_ref = ?, form = ?, active = ?, updated_at = now() WHERE tenant_id = ? AND id = ?",
                name, classicalRef, form, active, tenantId, id);
    }

    // ---- panchakarma -----------------------------------------------------------------------------------------------------

    UUID insertBlock(UUID tenantId, UUID patientId, UUID queueEntryId, UUID packageItemId, String name, int totalDays, LocalDate start, UUID staffId) {
        UUID id = jdbc.queryForObject("INSERT INTO panchakarma_blocks (tenant_id, patient_id, queue_entry_id, package_instance_item_id, name, total_days, start_date, created_by) " +
                "VALUES (?,?,?,?,?,?,?,?) RETURNING id", UUID.class, tenantId, patientId, queueEntryId, packageItemId, name, totalDays, Date.valueOf(start), staffId);
        jdbc.update("INSERT INTO panchakarma_days (tenant_id, block_id, day_no) SELECT ?, ?, g FROM generate_series(1, ?) g", tenantId, id, totalDays);
        return id;
    }

    Optional<BlockRow> blockForUpdate(UUID tenantId, UUID blockId) {
        return jdbc.query(BLOCK + " WHERE tenant_id = ? AND id = ? FOR UPDATE", (rs, i) -> block(rs), tenantId, blockId).stream().findFirst();
    }

    Optional<BlockRow> block(UUID tenantId, UUID blockId) {
        return jdbc.query(BLOCK + " WHERE tenant_id = ? AND id = ?", (rs, i) -> block(rs), tenantId, blockId).stream().findFirst();
    }

    List<BlockRow> blocksOfPatient(UUID tenantId, UUID patientId) {
        return jdbc.query(BLOCK + " WHERE tenant_id = ? AND patient_id = ? ORDER BY start_date DESC, created_at DESC, id", (rs, i) -> block(rs), tenantId, patientId);
    }

    List<DayRow> days(UUID tenantId, UUID blockId) {
        return jdbc.query("SELECT day_no, attended, therapist_note, marked_at FROM panchakarma_days WHERE tenant_id = ? AND block_id = ? ORDER BY day_no",
                (rs, i) -> new DayRow(rs.getInt("day_no"), rs.getBoolean("attended"), rs.getString("therapist_note"),
                        rs.getTimestamp("marked_at") == null ? null : rs.getTimestamp("marked_at").toInstant()), tenantId, blockId);
    }

    void markDay(UUID tenantId, UUID blockId, int dayNo, boolean attended, String note, UUID staffId) {
        jdbc.update("UPDATE panchakarma_days SET attended = ?, therapist_note = ?, marked_by = ?, marked_at = now() WHERE tenant_id = ? AND block_id = ? AND day_no = ?",
                attended, note, staffId, tenantId, blockId, dayNo);
    }

    void updateBlockState(UUID tenantId, UUID blockId, String status, LocalDate nextReminderOn) {
        jdbc.update("UPDATE panchakarma_blocks SET status = ?, next_reminder_on = ? WHERE tenant_id = ? AND id = ?", status,
                nextReminderOn == null ? null : Date.valueOf(nextReminderOn), tenantId, blockId);
    }

    private static final String BLOCK = "SELECT id, patient_id, queue_entry_id, package_instance_item_id, name, total_days, start_date, status, next_reminder_on FROM panchakarma_blocks";

    private static BlockRow block(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new BlockRow(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getObject("queue_entry_id", UUID.class),
                rs.getObject("package_instance_item_id", UUID.class), rs.getString("name"), rs.getInt("total_days"), rs.getDate("start_date").toLocalDate(),
                rs.getString("status"), rs.getDate("next_reminder_on") == null ? null : rs.getDate("next_reminder_on").toLocalDate());
    }
}

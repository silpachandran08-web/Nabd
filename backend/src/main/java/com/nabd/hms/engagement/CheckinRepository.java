package com.nabd.hms.engagement;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** COM-046: SQL for engagement_checkins and engagement_checkin_settings. RLS scopes every statement to the bound clinic. */
@Repository
class CheckinRepository {

    record Visit(UUID patientId, UUID doctorId) {
    }

    record Settings(boolean enabled, List<String> disabledVisitTypes) {
        static final Settings DEFAULTS = new Settings(true, List.of());
    }

    record Reply(UUID id, UUID encounterId) {
    }

    private final JdbcTemplate jdbc;

    CheckinRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Visit> visit(UUID tenantId, UUID entryId) {
        return jdbc.query("SELECT patient_id, doctor_id FROM queue_entries WHERE tenant_id = ? AND id = ? AND status = 'completed'",
                (rs, i) -> new Visit(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), tenantId, entryId).stream().findFirst();
    }

    Settings settings(UUID tenantId) {
        return jdbc.query("SELECT enabled, disabled_visit_types FROM engagement_checkin_settings WHERE tenant_id = ?", (rs, i) -> {
            Array a = rs.getArray(2);
            return new Settings(rs.getBoolean(1), a == null ? List.of() : List.of((String[]) a.getArray()));
        }, tenantId).stream().findFirst().orElse(Settings.DEFAULTS);
    }

    /** A vaccination visit: the nurse recorded a vaccine against this queue entry. */
    boolean vaccination(UUID tenantId, UUID entryId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM vaccine_records WHERE tenant_id = ? AND queue_entry_id = ?)", Boolean.class, tenantId, entryId));
    }

    /** Another booked visit for the patient between the two instants (the check-in would land right before it). */
    boolean otherVisitWithin(UUID tenantId, UUID patientId, Instant from, Instant to) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM appointments WHERE tenant_id = ? AND patient_id = ? "
                + "AND status IN ('scheduled', 'confirmed') AND start_time >= ? AND start_time < ?)", Boolean.class,
                tenantId, patientId, Timestamp.from(from), Timestamp.from(to)));
    }

    /** One check-in per visit; a redelivered event finds it (empty result). */
    Optional<UUID> insert(UUID tenantId, UUID encounterId, UUID patientId, UUID doctorId, Instant sendAt) {
        return jdbc.query("INSERT INTO engagement_checkins (tenant_id, encounter_id, patient_id, doctor_id, send_at) VALUES (?,?,?,?,?) "
                + "ON CONFLICT (tenant_id, encounter_id) DO NOTHING RETURNING id", (rs, i) -> rs.getObject(1, UUID.class),
                tenantId, encounterId, patientId, doctorId, Timestamp.from(sendAt)).stream().findFirst();
    }

    void delete(UUID id) {
        jdbc.update("DELETE FROM engagement_checkins WHERE id = ?", id);
    }

    void setRequest(UUID id, UUID requestId) {
        jdbc.update("UPDATE engagement_checkins SET request_id = ? WHERE id = ?", requestId, id);
    }

    /** The patient's newest check-in that was sent (its send time has come) and not answered yet; answered in the same statement, so a second press finds none. */
    Optional<Reply> answerOpen(UUID tenantId, UUID patientId, String response, String routedTo, Instant now) {
        return jdbc.query("""
                UPDATE engagement_checkins SET response = ?, routed_to = ?, responded_at = ?
                 WHERE id = (SELECT id FROM engagement_checkins WHERE tenant_id = ? AND patient_id = ? AND response = 'none' AND send_at <= ?
                              ORDER BY send_at DESC LIMIT 1 FOR UPDATE)
                RETURNING id, encounter_id""", (rs, i) -> new Reply(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)),
                response, routedTo, Timestamp.from(now), tenantId, patientId, Timestamp.from(now)).stream().findFirst();
    }
}

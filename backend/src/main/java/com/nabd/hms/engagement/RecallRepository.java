package com.nabd.hms.engagement;

import com.nabd.hms.engagement.dto.RecallOrderResponse;
import com.nabd.hms.engagement.dto.VaccineDueResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class RecallRepository {

    record Encounter(UUID patientId, UUID doctorId, LocalDate visitDate) {
    }

    private static final String COLS = "id, due_date, status, interval_days, reason_code, booked_appointment_id";
    private static final RowMapper<RecallOrderResponse> ROW = (rs, i) -> new RecallOrderResponse(
            rs.getObject("id", UUID.class), rs.getObject("due_date", LocalDate.class), rs.getString("status"),
            (Integer) rs.getObject("interval_days"), rs.getString("reason_code"), rs.getObject("booked_appointment_id", UUID.class));

    private final JdbcTemplate jdbc;

    RecallRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The visit (queue entry) the consult closes; queue_date is already the clinic-local date (ClinicClock at check-in). */
    Optional<Encounter> encounter(UUID tenantId, UUID encounterId) {
        return jdbc.query("SELECT patient_id, doctor_id, queue_date FROM queue_entries WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Encounter(rs.getObject("patient_id", UUID.class), rs.getObject("doctor_id", UUID.class),
                        rs.getObject("queue_date", LocalDate.class)), tenantId, encounterId).stream().findFirst();
    }

    /** The soonest scheduled follow-up with this doctor still ahead: booked before the recall chip was tapped. */
    Optional<UUID> upcomingFollowUp(UUID tenantId, UUID patientId, UUID doctorId, Instant now) {
        return jdbc.queryForList("SELECT id FROM appointments WHERE tenant_id = ? AND patient_id = ? AND doctor_id = ? "
                        + "AND is_follow_up AND status = 'scheduled' AND start_time > ? ORDER BY start_time LIMIT 1",
                UUID.class, tenantId, patientId, doctorId, Timestamp.from(now)).stream().findFirst();
    }

    UUID insert(UUID tenantId, UUID patientId, UUID encounterId, UUID doctorId, UUID ruleId, String reasonCode, int intervalDays,
                LocalDate dueDate, String status, UUID bookedAppointmentId, UUID createdBy) {
        return jdbc.queryForObject("INSERT INTO recall_orders (tenant_id, patient_id, source_encounter_id, doctor_id, rule_id, source, "
                        + "reason_code, interval_days, due_date, status, booked_appointment_id, created_by) "
                        + "VALUES (?,?,?,?,?,'consult',?,?,?,?,?,?) RETURNING id", UUID.class,
                tenantId, patientId, encounterId, doctorId, ruleId, reasonCode, intervalDays, Date.valueOf(dueDate), status,
                bookedAppointmentId, createdBy);
    }

    List<RecallOrderResponse> forEncounter(UUID tenantId, UUID encounterId) {
        return jdbc.query("SELECT " + COLS + " FROM recall_orders WHERE tenant_id = ? AND source_encounter_id = ?", ROW, tenantId, encounterId);
    }

    Optional<RecallOrderResponse> find(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + COLS + " FROM recall_orders WHERE tenant_id = ? AND id = ?", ROW, tenantId, id).stream().findFirst();
    }

    /**
     * CLN-043: open vaccine recalls due by {@code today} of the patients this doctor has today: an appointment still
     * scheduled/arrived in [from, to), or a queue entry of that clinic date (arrived). Consent gate as every clinical read;
     * own-patients holds by construction (each row is the caller's own appointment or queue entry).
     */
    List<VaccineDueResponse> vaccinesDue(UUID tenantId, UUID doctorId, LocalDate today, Instant from, Instant to) {
        return jdbc.query("""
                WITH today AS (
                  SELECT patient_id, bool_or(arrived) AS arrived FROM (
                    SELECT patient_id, true AS arrived FROM queue_entries
                     WHERE tenant_id = ? AND doctor_id = ? AND queue_date = ? AND status NOT IN ('no_show', 'transferred_out')
                    UNION ALL
                    SELECT patient_id, status = 'arrived' FROM appointments
                     WHERE tenant_id = ? AND doctor_id = ? AND status IN ('scheduled', 'arrived') AND start_time >= ? AND start_time < ?
                  ) t GROUP BY patient_id)
                SELECT r.id, r.patient_id, r.due_date, r.reason_code, today.arrived
                  FROM recall_orders r JOIN today ON today.patient_id = r.patient_id
                 WHERE r.tenant_id = ? AND r.source = 'vaccine' AND r.status IN ('pending', 'messaged', 'booked', 'callback')
                   AND r.due_date <= ?
                """ + com.nabd.hms.patient.api.ConsentGateSql.gate("r.patient_id", "r.tenant_id")
                        + "ORDER BY r.due_date, r.id",
                (rs, i) -> new VaccineDueResponse(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class),
                        rs.getObject("due_date", LocalDate.class), rs.getString("reason_code"), rs.getBoolean("arrived")),
                tenantId, doctorId, Date.valueOf(today), tenantId, doctorId, Timestamp.from(from), Timestamp.from(to),
                tenantId, Date.valueOf(today));
    }

    /** The patient's oldest-due open recall with this doctor (or none named) becomes 'booked'; returns its id. */
    Optional<UUID> markBooked(UUID tenantId, UUID patientId, UUID doctorId, UUID appointmentId) {
        return jdbc.queryForList("""
                UPDATE recall_orders SET status = 'booked', booked_appointment_id = ?, updated_at = now()
                 WHERE id = (SELECT id FROM recall_orders
                              WHERE tenant_id = ? AND patient_id = ? AND (doctor_id = ? OR doctor_id IS NULL)
                                AND status IN ('pending', 'messaged', 'callback')
                              ORDER BY due_date, created_at LIMIT 1 FOR UPDATE)
                RETURNING id""", UUID.class, appointmentId, tenantId, patientId, doctorId).stream().findFirst();
    }

    // ---- COM-054: booked-from-any-route matcher, cancel/move follow-through, and the due job's reads and writes ----

    /** An open recall of the patient (this doctor or none named) whose +-window around its due date holds {@code day} becomes 'booked'. */
    Optional<UUID> markBookedInWindow(UUID tenantId, UUID patientId, UUID doctorId, UUID appointmentId, LocalDate day, int windowDays) {
        return jdbc.queryForList("""
                UPDATE recall_orders SET status = 'booked', booked_appointment_id = ?, updated_at = now()
                 WHERE id = (SELECT id FROM recall_orders
                              WHERE tenant_id = ? AND patient_id = ? AND (doctor_id = ? OR doctor_id IS NULL)
                                AND status IN ('pending', 'messaged', 'callback')
                                AND ? BETWEEN due_date - ? AND due_date + ?
                                AND NOT EXISTS (SELECT 1 FROM recall_orders b WHERE b.tenant_id = ? AND b.booked_appointment_id = ?)
                              ORDER BY due_date, created_at LIMIT 1 FOR UPDATE)
                RETURNING id""", UUID.class, appointmentId, tenantId, patientId, doctorId, Date.valueOf(day), windowDays, windowDays,
                tenantId, appointmentId).stream().findFirst();
    }

    /** COM-052: the follow-up was cancelled, so the recall is open again (messaged if a reminder already went, else pending). */
    Optional<UUID> reopen(UUID tenantId, UUID appointmentId) {
        return jdbc.queryForList("""
                UPDATE recall_orders SET status = CASE WHEN messages_sent > 0 THEN 'messaged' ELSE 'pending' END,
                       booked_appointment_id = NULL, updated_at = now()
                 WHERE tenant_id = ? AND booked_appointment_id = ? AND status = 'booked' RETURNING id""", UUID.class, tenantId, appointmentId)
                .stream().findFirst();
    }

    /** A reschedule or an accepted alternative replaced the appointment: the recall follows it. */
    void moveBooking(UUID tenantId, UUID oldAppointmentId, UUID newAppointmentId) {
        jdbc.update("UPDATE recall_orders SET booked_appointment_id = ?, updated_at = now() WHERE tenant_id = ? AND booked_appointment_id = ? AND status = 'booked'",
                newAppointmentId, tenantId, oldAppointmentId);
    }

    record Due(UUID id, UUID patientId, UUID doctorId, LocalDate dueDate, String status, int messagesSent, Instant lastMessagedAt,
               int maxMessages, int callbackAfterDays) {
    }

    /** Open recalls due within the lead window, locked for this pass. A rule's max_messages / callback_after_days apply; a consult recall uses the defaults. */
    List<Due> due(UUID tenantId, LocalDate upTo, int limit) {
        return jdbc.query("""
                SELECT o.id, o.patient_id, o.doctor_id, o.due_date, o.status, o.messages_sent, o.last_messaged_at,
                       COALESCE(r.max_messages, 2) AS max_messages, COALESCE(r.callback_after_days, 7) AS callback_after_days
                  FROM recall_orders o LEFT JOIN recall_rules r ON r.tenant_id = o.tenant_id AND r.id = o.rule_id
                 WHERE o.tenant_id = ? AND o.status IN ('pending', 'messaged') AND o.due_date <= ?
                 ORDER BY o.due_date, o.id LIMIT ? FOR UPDATE OF o SKIP LOCKED""",
                (rs, i) -> new Due(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getObject("doctor_id", UUID.class),
                        rs.getObject("due_date", LocalDate.class), rs.getString("status"), rs.getInt("messages_sent"),
                        rs.getTimestamp("last_messaged_at") == null ? null : rs.getTimestamp("last_messaged_at").toInstant(),
                        rs.getInt("max_messages"), rs.getInt("callback_after_days")), tenantId, Date.valueOf(upTo), limit);
    }

    /** Any booking of the patient with this doctor (or any doctor when the recall names none) inside [from, to). */
    Optional<UUID> bookingBetween(UUID tenantId, UUID patientId, UUID doctorId, Instant from, Instant to) {
        return jdbc.queryForList("SELECT id FROM appointments WHERE tenant_id = ? AND patient_id = ? AND (?::uuid IS NULL OR doctor_id = ?::uuid) "
                        + "AND status IN ('scheduled', 'arrived', 'completed') AND start_time >= ? AND start_time < ? ORDER BY start_time LIMIT 1",
                UUID.class, tenantId, patientId, doctorId, doctorId, Timestamp.from(from), Timestamp.from(to)).stream().findFirst();
    }

    void markBookedById(UUID tenantId, UUID id, UUID appointmentId) {
        jdbc.update("UPDATE recall_orders SET status = 'booked', booked_appointment_id = ?, updated_at = now() WHERE tenant_id = ? AND id = ?", appointmentId, tenantId, id);
    }

    void markMessaged(UUID tenantId, UUID id, Instant at) {
        jdbc.update("UPDATE recall_orders SET status = 'messaged', messages_sent = messages_sent + 1, last_messaged_at = ?, updated_at = now() WHERE tenant_id = ? AND id = ?",
                Timestamp.from(at), tenantId, id);
    }

    void markCallback(UUID tenantId, UUID id, LocalDate callbackAfter) {
        jdbc.update("UPDATE recall_orders SET status = 'callback', callback_after = ?, updated_at = now() WHERE tenant_id = ? AND id = ?",
                Date.valueOf(callbackAfter), tenantId, id);
    }
}

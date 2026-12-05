package com.nabd.hms.engagement;

import com.nabd.hms.patient.api.ConsentGateSql;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** COM-055: the desk callback list, the call log and the recall report. SQL only; the rules are in RecallCallbackService. */
@Repository
class RecallCallbackRepository {

    /** The cap on each source of the callback list; the list is a desk worklist, not a register (shortcut: raise or key-set page when a clinic exceeds it). */
    static final int SOURCE_CAP = 500;

    record RecallRow(UUID id, UUID patientId, String patientName, String phone, UUID doctorId, String reason, LocalDate dueDate,
                     int messagesSent, int attempts, String lastOutcome, LocalDate snoozeUntil) {
    }

    record MissedRow(UUID appointmentId, UUID patientId, String patientName, String phone, UUID doctorId, Instant start) {
    }

    record Open(UUID id, UUID patientId, UUID doctorId, String status) {
    }

    record ReportRow(String key, String label, int due, int messaged, int booked, long revenueMinor) {
    }

    private final JdbcTemplate jdbc;

    RecallCallbackRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Recalls in 'callback' whose last call was not a snooze running past {@code today} (a no-answer stays, with its try-again date); a patient who withdrew data-processing consent is not shown (as every clinical read). */
    List<RecallRow> callbackRecalls(UUID tenantId, UUID doctorId, LocalDate today) {
        return jdbc.query("""
                SELECT o.id, o.patient_id, p.name AS patient_name, p.phone, o.doctor_id, COALESCE(r.name, o.reason_code) AS reason,
                       o.due_date, o.messages_sent, l.attempts, l.outcome, l.snooze_until
                  FROM recall_orders o
                  JOIN patients p ON p.tenant_id = o.tenant_id AND p.id = o.patient_id
                  LEFT JOIN recall_rules r ON r.tenant_id = o.tenant_id AND r.id = o.rule_id
                  LEFT JOIN LATERAL (SELECT count(*) OVER () AS attempts, c.outcome, c.snooze_until FROM recall_call_outcomes c
                                      WHERE c.tenant_id = o.tenant_id AND c.recall_id = o.id ORDER BY c.at DESC, c.id DESC LIMIT 1) l ON true
                 WHERE o.tenant_id = ? AND o.status = 'callback' AND (l.outcome IS DISTINCT FROM 'snoozed' OR l.snooze_until <= ?)
                   AND (?::uuid IS NULL OR o.doctor_id = ?::uuid) """
                        + ConsentGateSql.gate("o.patient_id", "o.tenant_id")
                        + "ORDER BY o.due_date, o.id LIMIT " + SOURCE_CAP,
                (rs, i) -> new RecallRow(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getString("patient_name"),
                        rs.getString("phone"), rs.getObject("doctor_id", UUID.class), rs.getString("reason"), rs.getObject("due_date", LocalDate.class),
                        rs.getInt("messages_sent"), rs.getInt("attempts"), rs.getString("outcome"),
                        rs.getObject("snooze_until", LocalDate.class)),
                tenantId, Date.valueOf(today), doctorId, doctorId);
    }

    /** The NB-116 rule (AppointmentRepository.listCallbackList): a no-show, or a follow-up still 'scheduled' and started before {@code staleBefore}. */
    List<MissedRow> missedFollowUps(UUID tenantId, UUID doctorId, Instant staleBefore) {
        return jdbc.query("""
                SELECT a.id, a.patient_id, p.name AS patient_name, p.phone, a.doctor_id, a.start_time
                  FROM appointments a JOIN patients p ON p.tenant_id = a.tenant_id AND p.id = a.patient_id
                 WHERE a.tenant_id = ? AND a.is_follow_up = true
                   AND (a.status = 'no_show' OR (a.status = 'scheduled' AND a.start_time < ?))
                   AND (?::uuid IS NULL OR a.doctor_id = ?::uuid) """
                        + ConsentGateSql.gate("a.patient_id", "a.tenant_id")
                        + "ORDER BY a.start_time LIMIT " + SOURCE_CAP,
                (rs, i) -> new MissedRow(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getString("patient_name"),
                        rs.getString("phone"), rs.getObject("doctor_id", UUID.class), rs.getTimestamp("start_time").toInstant()),
                tenantId, Timestamp.from(staleBefore), doctorId, doctorId);
    }

    /** The recall, locked so two desks logging at once serialise. */
    Optional<Open> lock(UUID tenantId, UUID recallId) {
        return jdbc.query("SELECT id, patient_id, doctor_id, status FROM recall_orders WHERE tenant_id = ? AND id = ? FOR UPDATE",
                (rs, i) -> new Open(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getObject("doctor_id", UUID.class),
                        rs.getString("status")), tenantId, recallId).stream().findFirst();
    }

    /** The patient's own live appointment (any doctor): scheduled, arrived or completed. */
    boolean appointmentOfPatient(UUID tenantId, UUID appointmentId, UUID patientId) {
        return !jdbc.queryForList("SELECT 1 FROM appointments WHERE tenant_id = ? AND id = ? AND patient_id = ? AND status IN ('scheduled', 'arrived', 'completed')",
                Integer.class, tenantId, appointmentId, patientId).isEmpty();
    }

    /** The patient's soonest scheduled appointment from {@code now}, with this doctor when the recall names one. */
    Optional<UUID> nextAppointment(UUID tenantId, UUID patientId, UUID doctorId, Instant now) {
        return jdbc.queryForList("SELECT id FROM appointments WHERE tenant_id = ? AND patient_id = ? AND (?::uuid IS NULL OR doctor_id = ?::uuid) "
                        + "AND status = 'scheduled' AND start_time >= ? ORDER BY start_time LIMIT 1",
                UUID.class, tenantId, patientId, doctorId, doctorId, Timestamp.from(now)).stream().findFirst();
    }

    void insertOutcome(UUID tenantId, UUID recallId, UUID staffId, String outcome, LocalDate snoozeUntil, UUID appointmentId) {
        jdbc.update("INSERT INTO recall_call_outcomes (tenant_id, recall_id, staff_id, outcome, snooze_until, appointment_id) VALUES (?,?,?,?,?,?)",
                tenantId, recallId, staffId, outcome, snoozeUntil == null ? null : Date.valueOf(snoozeUntil), appointmentId);
    }

    int attempts(UUID tenantId, UUID recallId) {
        return jdbc.queryForObject("SELECT count(*) FROM recall_call_outcomes WHERE tenant_id = ? AND recall_id = ?", Integer.class, tenantId, recallId);
    }

    /** The clinic's currency (V1921 tenant_currency, from its region). */
    String currency(UUID tenantId) {
        return jdbc.queryForObject("SELECT tenant_currency(?)", String.class, tenantId);
    }

    void setStatus(UUID tenantId, UUID recallId, String status, UUID bookedAppointmentId) {
        jdbc.update("UPDATE recall_orders SET status = ?, booked_appointment_id = COALESCE(?, booked_appointment_id), updated_at = now() WHERE tenant_id = ? AND id = ?",
                status, bookedAppointmentId, tenantId, recallId);
    }

    /**
     * Recalls due in [from, to] grouped by rule or doctor. A recall counts as booked while it holds a booking; its revenue is the total of the
     * non-void invoices of the visits those bookings became. A recall closed by the system (superseded, no call logged) is not a due recall.
     */
    List<ReportRow> report(UUID tenantId, LocalDate from, LocalDate to, boolean byRule) {
        String key = byRule ? "COALESCE(o.rule_id::text, 'consult')" : "COALESCE(o.doctor_id::text, 'none')";
        String label = byRule ? "COALESCE(max(r.name), '')" : "''";
        return jdbc.query("SELECT " + key + " AS k, " + label + " AS label, count(*)::int AS due, "
                        + "count(*) FILTER (WHERE o.messages_sent > 0)::int AS messaged, "
                        + "count(*) FILTER (WHERE o.booked_appointment_id IS NOT NULL)::int AS booked, "
                        + "COALESCE(sum(rev.amt), 0)::bigint AS revenue "
                        + """
                          FROM recall_orders o
                          LEFT JOIN recall_rules r ON r.tenant_id = o.tenant_id AND r.id = o.rule_id
                          LEFT JOIN LATERAL (SELECT sum(i.total_minor) AS amt FROM queue_entries q
                                               JOIN invoices i ON i.tenant_id = q.tenant_id AND i.queue_entry_id = q.id
                                              WHERE q.tenant_id = o.tenant_id AND q.appointment_id = o.booked_appointment_id
                                                AND i.status NOT IN ('void', 'cancelled', 'refunded')) rev ON o.booked_appointment_id IS NOT NULL
                         WHERE o.tenant_id = ? AND o.due_date BETWEEN ? AND ?
                           AND NOT (o.status = 'cancelled' AND NOT EXISTS (SELECT 1 FROM recall_call_outcomes c WHERE c.tenant_id = o.tenant_id AND c.recall_id = o.id))
                         GROUP BY k ORDER BY due DESC, k""",
                (rs, i) -> new ReportRow(rs.getString("k"), rs.getString("label"), rs.getInt("due"), rs.getInt("messaged"), rs.getInt("booked"),
                        rs.getLong("revenue")),
                tenantId, Date.valueOf(from), Date.valueOf(to));
    }
}

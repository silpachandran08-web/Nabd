package com.nabd.hms.lab;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PHL-050: lab_critical_alerts, their step log, call logs and the clinic's chain. Every call names the tenant (RLS is the second lock). */
@Repository
class LabCriticalRepository {

    record Alert(UUID id, UUID resultId, UUID orderId, UUID patientId, UUID orderingDoctorId, UUID raisedBy, int step, Instant nextStepAt,
                 String status, int failedAttempts, UUID acknowledgedBy, Instant acknowledgedAt, String actionNote, Instant createdAt) {
    }

    record Step(int step, int delayMinutes, String targetKind, String channel) {
    }

    record StepLog(int step, String outcome, Instant at) {
    }

    record Call(UUID id, UUID alertId, String calledName, String outcome, boolean readBack, String note, Instant at, UUID by) {
    }

    private static final String COLS = "id, result_id, order_id, patient_id, ordering_doctor_id, raised_by, step, next_step_at, status, failed_attempts, "
            + "acknowledged_by, acknowledged_at, action_note, created_at";
    private static final RowMapper<Alert> ALERT = (rs, i) -> new Alert(rs.getObject("id", UUID.class), rs.getObject("result_id", UUID.class),
            rs.getObject("order_id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getObject("ordering_doctor_id", UUID.class),
            rs.getObject("raised_by", UUID.class), rs.getInt("step"), instant(rs.getTimestamp("next_step_at")), rs.getString("status"),
            rs.getInt("failed_attempts"), rs.getObject("acknowledged_by", UUID.class), instant(rs.getTimestamp("acknowledged_at")),
            rs.getString("action_note"), instant(rs.getTimestamp("created_at")));

    private final JdbcTemplate jdbc;

    LabCriticalRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    /** null when this result already has an open alert. */
    UUID insert(UUID tenantId, UUID resultId, UUID orderId, UUID patientId, UUID doctorId, UUID raisedBy, Instant now) {
        return jdbc.query("INSERT INTO lab_critical_alerts (tenant_id, result_id, order_id, patient_id, ordering_doctor_id, raised_by, next_step_at, created_at) "
                        + "VALUES (?,?,?,?,?,?,?,?) ON CONFLICT (tenant_id, result_id) WHERE status = 'open' DO NOTHING RETURNING id",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, resultId, orderId, patientId, doctorId, raisedBy, Timestamp.from(now), Timestamp.from(now))
                .stream().findFirst().orElse(null);
    }

    Optional<Alert> find(UUID tenantId, UUID id, boolean forUpdate) {
        return jdbc.query("SELECT " + COLS + " FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?" + (forUpdate ? " FOR UPDATE" : ""), ALERT, tenantId, id)
                .stream().findFirst();
    }

    /** Open alerts whose next step is due; rows another worker holds are skipped. */
    List<UUID> dueIds(UUID tenantId, Instant now) {
        return jdbc.queryForList("SELECT id FROM lab_critical_alerts WHERE tenant_id = ? AND status = 'open' AND next_step_at IS NOT NULL AND next_step_at <= ? "
                + "ORDER BY next_step_at FOR UPDATE SKIP LOCKED", UUID.class, tenantId, Timestamp.from(now));
    }

    List<Step> chain(UUID tenantId) {
        return jdbc.query("SELECT step, delay_minutes, target_kind, channel FROM lab_escalation_chains WHERE tenant_id = ? ORDER BY step",
                (rs, i) -> new Step(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4)), tenantId);
    }

    void logStep(UUID tenantId, UUID alertId, Step s, String outcome, String detail) {
        jdbc.update("INSERT INTO lab_critical_alert_steps (alert_id, tenant_id, step, target_kind, channel, outcome, detail) VALUES (?,?,?,?,?,?,?)",
                alertId, tenantId, s.step(), s.targetKind(), s.channel(), outcome, detail);
    }

    void advance(UUID tenantId, UUID alertId, int step, Instant nextStepAt) {
        jdbc.update("UPDATE lab_critical_alerts SET step = ?, next_step_at = ?, failed_attempts = 0 WHERE tenant_id = ? AND id = ?",
                step, nextStepAt == null ? null : Timestamp.from(nextStepAt), tenantId, alertId);
    }

    void failed(UUID tenantId, UUID alertId) {
        jdbc.update("UPDATE lab_critical_alerts SET failed_attempts = failed_attempts + 1 WHERE tenant_id = ? AND id = ?", tenantId, alertId);
    }

    /** From open, or late from expired_logged. */
    boolean acknowledge(UUID tenantId, UUID alertId, UUID by, String note, Instant now) {
        return jdbc.update("UPDATE lab_critical_alerts SET status = 'acknowledged', acknowledged_by = ?, acknowledged_at = ?, action_note = ?, next_step_at = NULL "
                + "WHERE tenant_id = ? AND id = ? AND status <> 'acknowledged'", by, Timestamp.from(now), note, tenantId, alertId) == 1;
    }

    /** Closes the open alert(s) of a result whose value was amended; no new status, so no migration (expired_logged = closed without an ack). */
    List<UUID> closeOpenForResult(UUID tenantId, UUID resultId) {
        return jdbc.queryForList("UPDATE lab_critical_alerts SET status = 'expired_logged', next_step_at = NULL WHERE tenant_id = ? AND result_id = ? AND status = 'open' RETURNING id",
                UUID.class, tenantId, resultId);
    }

    void expireLogged(UUID tenantId, UUID alertId) {
        jdbc.update("UPDATE lab_critical_alerts SET status = 'expired_logged' WHERE tenant_id = ? AND id = ? AND status = 'open'", tenantId, alertId);
    }

    UUID addCall(UUID tenantId, UUID alertId, String calledName, String outcome, boolean readBack, String note, UUID by, Instant now) {
        return jdbc.queryForObject("INSERT INTO lab_critical_call_logs (tenant_id, alert_id, called_name, outcome, read_back, note, logged_at, logged_by) "
                + "VALUES (?,?,?,?,?,?,?,?) RETURNING id", UUID.class, tenantId, alertId, calledName, outcome, readBack, note, Timestamp.from(now), by);
    }

    List<Call> calls(UUID tenantId, UUID alertId) {
        return jdbc.query("SELECT id, alert_id, called_name, outcome, read_back, note, logged_at, logged_by FROM lab_critical_call_logs WHERE tenant_id = ? AND alert_id = ? "
                        + "ORDER BY logged_at", (rs, i) -> new Call(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
                        rs.getBoolean(5), rs.getString(6), instant(rs.getTimestamp(7)), rs.getObject(8, UUID.class)), tenantId, alertId);
    }

    /** Alerts still needing someone: open ones, oldest first. */
    List<Alert> open(UUID tenantId, int limit) {
        return jdbc.query("SELECT " + COLS + " FROM lab_critical_alerts WHERE tenant_id = ? AND status = 'open' ORDER BY created_at LIMIT ?", ALERT, tenantId, limit);
    }

    /** Pilot metric: alerts raised in the window, and how many were acknowledged within the limit. */
    int[] metric(UUID tenantId, Instant since, int limitMinutes) {
        return jdbc.queryForObject("SELECT count(*), count(*) FILTER (WHERE status = 'acknowledged' AND acknowledged_at <= created_at + make_interval(mins => ?)) "
                + "FROM lab_critical_alerts WHERE tenant_id = ? AND created_at >= ?", (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2)},
                limitMinutes, tenantId, Timestamp.from(since));
    }

    /** What the alert is about, for the doctor's screen: test name, value with unit, flag. Never goes into a message. */
    String[] resultLine(UUID tenantId, UUID resultId) {
        return jdbc.query("SELECT t.name, coalesce(r.value_numeric::text, r.value_text), r.unit, r.flag FROM lab_results r JOIN lab_tests t ON t.id = r.test_id "
                + "WHERE r.tenant_id = ? AND r.id = ?", (rs, i) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)}, tenantId, resultId)
                .stream().findFirst().orElse(new String[]{null, null, null, null});
    }

    List<StepLog> steps(UUID tenantId, UUID alertId) {
        return jdbc.query("SELECT step, outcome, at FROM lab_critical_alert_steps WHERE tenant_id = ? AND alert_id = ? ORDER BY step",
                (rs, i) -> new StepLog(rs.getInt(1), rs.getString(2), instant(rs.getTimestamp(3))), tenantId, alertId);
    }
}

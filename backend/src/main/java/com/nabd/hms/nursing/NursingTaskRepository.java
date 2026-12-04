package com.nabd.hms.nursing;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-017: SQL for nursing_tasks. RLS scopes every statement to the caller's tenant. Every transition is a compare-and-set on status. */
@Repository
class NursingTaskRepository {

    record Task(UUID id, UUID patientId, String patientName, UUID queueEntryId, UUID createdBy, UUID assigneeStaffId, String assigneeRole, String title,
                String details, Instant dueAt, String status, UUID acknowledgedBy, String acknowledgedByName, Instant acknowledgedAt, Instant completedAt,
                String completionNote, Instant escalatedAt, String declineReason, Instant createdAt) {}

    private static final String SELECT = """
            SELECT t.id, t.patient_id, p.name, t.queue_entry_id, t.created_by, t.assignee_staff_id, t.assignee_role, t.title, t.details, t.due_at, t.status,
                   t.acknowledged_by, a.name, t.acknowledged_at, t.completed_at, t.completion_note, t.escalated_at, t.decline_reason, t.created_at
              FROM nursing_tasks t
              JOIN patients p ON p.tenant_id = t.tenant_id AND p.id = t.patient_id
              LEFT JOIN staff a ON a.id = t.acknowledged_by""";

    private final JdbcTemplate jdbc;

    NursingTaskRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Task task(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Task(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getObject(4, UUID.class), rs.getObject(5, UUID.class),
                rs.getObject(6, UUID.class), rs.getString(7), rs.getString(8), rs.getString(9), rs.getTimestamp(10).toInstant(), rs.getString(11),
                rs.getObject(12, UUID.class), rs.getString(13), instant(rs.getTimestamp(14)), instant(rs.getTimestamp(15)), rs.getString(16),
                instant(rs.getTimestamp(17)), rs.getString(18), rs.getTimestamp(19).toInstant());
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    boolean patientExists(UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM patients WHERE id = ?)", Boolean.class, patientId));
    }

    boolean visitMatchesPatient(UUID queueEntryId, UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM queue_entries WHERE id = ? AND patient_id = ?)", Boolean.class, queueEntryId, patientId));
    }

    boolean isChargeNurse(UUID staffId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT COALESCE((SELECT is_charge_nurse FROM staff WHERE id = ? AND status = 'active'), false)", Boolean.class, staffId));
    }

    UUID insert(UUID tenant, UUID patient, UUID queueEntry, UUID createdBy, UUID assigneeStaff, String assigneeRole, String title, String details, Instant dueAt) {
        return jdbc.queryForObject("""
                INSERT INTO nursing_tasks (tenant_id, patient_id, queue_entry_id, created_by, assignee_staff_id, assignee_role, title, details, due_at)
                VALUES (?,?,?,?,?,?,?,?,?) RETURNING id""", UUID.class, tenant, patient, queueEntry, createdBy, assigneeStaff, assigneeRole, title, details, Timestamp.from(dueAt));
    }

    Optional<Task> find(UUID id) {
        return jdbc.query(SELECT + " WHERE t.id = ?", NursingTaskRepository::task, id).stream().findFirst();
    }

    /** Open -> acknowledged, one winner: the row that is no longer open updates nothing (the loser gets a 409). */
    boolean acknowledge(UUID id, UUID staff) {
        return jdbc.update("UPDATE nursing_tasks SET status = 'acknowledged', acknowledged_by = ?, acknowledged_at = now() WHERE id = ? AND status = 'open'", staff, id) == 1;
    }

    boolean complete(UUID id, UUID staff, String note) {
        return jdbc.update("UPDATE nursing_tasks SET status = 'done', completed_at = now(), completion_note = ? WHERE id = ? AND status = 'acknowledged' AND acknowledged_by = ?",
                note, id, staff) == 1;
    }

    boolean decline(UUID id, UUID staff, String reason) {
        return jdbc.update("""
                UPDATE nursing_tasks SET status = 'declined', declined_by = ?, decline_reason = ?
                 WHERE id = ? AND (status = 'open' OR (status = 'acknowledged' AND acknowledged_by = ?))""", staff, reason, id, staff) == 1;
    }

    /**
     * view: mine (assigned to me or taken by me), role (assigned to my role; a charge nurse also sees every escalated task), created (by me).
     * statuses: the statuses to show. Keyset on (due_at, id).
     */
    List<Task> list(String view, UUID me, String myRole, boolean chargeNurse, List<String> statuses, UUID queueEntryId, Instant afterDue, UUID afterId, int limit) {
        StringBuilder q = new StringBuilder(SELECT + " WHERE t.status = ANY (?::text[])");
        ArrayList<Object> a = new ArrayList<>();
        a.add("{" + String.join(",", statuses) + "}");
        switch (view) {
            case "mine" -> { q.append(" AND (t.assignee_staff_id = ? OR t.acknowledged_by = ?)"); a.add(me); a.add(me); }
            case "role" -> {
                q.append(" AND (t.assignee_role = ?").append(chargeNurse ? " OR t.escalated_at IS NOT NULL" : "").append(")");
                a.add(myRole);
            }
            case "created" -> { q.append(" AND t.created_by = ?"); a.add(me); }
            default -> throw new IllegalArgumentException("view");
        }
        if (queueEntryId != null) { q.append(" AND t.queue_entry_id = ?"); a.add(queueEntryId); }
        if (afterDue != null) { q.append(" AND (t.due_at, t.id) > (?, ?)"); a.add(Timestamp.from(afterDue)); a.add(afterId); }
        q.append(" ORDER BY t.due_at, t.id LIMIT ?");
        a.add(limit);
        return jdbc.query(q.toString(), NursingTaskRepository::task, a.toArray());
    }

    /** Unacknowledged tasks overdue before the cutoff that were not escalated yet; marked in the same statement so a second run finds none. */
    List<UUID> escalateOverdue(Instant cutoff) {
        return jdbc.query("UPDATE nursing_tasks SET escalated_at = now() WHERE status = 'open' AND escalated_at IS NULL AND due_at < ? RETURNING id",
                (rs, i) -> rs.getObject(1, UUID.class), Timestamp.from(cutoff));
    }
}

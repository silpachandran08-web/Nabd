package com.nabd.hms.engagement;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** COM-058: SQL for complaints and complaint_events. RLS scopes every statement to the bound clinic. */
@Repository
class ComplaintRepository {

    static final String OPEN = "status IN ('new', 'in_progress', 'escalated')";

    record Row(UUID id, String publicRef, UUID patientId, UUID encounterId, String category, String channel, byte[] descriptionEnc, int level, String status,
               UUID assignedStaffId, Instant slaDueAt, Instant statutoryDueAt, Instant acknowledgedAt, Instant resolvedAt, boolean privacy, Instant createdAt,
               String patientName) {
        boolean open() {
            return "new".equals(status) || "in_progress".equals(status) || "escalated".equals(status);
        }
    }

    record EventRow(long id, String kind, String actorRef, byte[] noteEnc, Instant at) {
    }

    private static final String COLS = "c.id, c.public_ref, c.patient_id, c.encounter_id, c.category, c.channel, c.description_enc, c.level, c.status, c.assigned_staff_id, "
            + "c.sla_due_at, c.statutory_due_at, c.acknowledged_at, c.resolved_at, c.privacy, c.created_at, p.name AS patient_name";
    private static final String FROM = " FROM complaints c LEFT JOIN patients p ON p.tenant_id = c.tenant_id AND p.id = c.patient_id ";

    private static final RowMapper<Row> ROW = (rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getString("public_ref"), rs.getObject("patient_id", UUID.class),
            rs.getObject("encounter_id", UUID.class), rs.getString("category"), rs.getString("channel"), rs.getBytes("description_enc"), rs.getInt("level"),
            rs.getString("status"), rs.getObject("assigned_staff_id", UUID.class), rs.getTimestamp("sla_due_at").toInstant(), instant(rs.getTimestamp("statutory_due_at")),
            instant(rs.getTimestamp("acknowledged_at")), instant(rs.getTimestamp("resolved_at")), rs.getBoolean("privacy"), rs.getTimestamp("created_at").toInstant(),
            rs.getString("patient_name"));

    private final JdbcTemplate jdbc;

    ComplaintRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    void insert(UUID id, UUID tenantId, String ref, UUID patientId, UUID encounterId, String category, String channel, byte[] descriptionEnc, int level, Instant slaDueAt,
                Instant statutoryDueAt, boolean privacy, Instant now) {
        jdbc.update("INSERT INTO complaints (id, tenant_id, public_ref, patient_id, encounter_id, category, channel, description_enc, level, status, sla_due_at, statutory_due_at, privacy, created_at) "
                + "VALUES (?,?,?,?,?,?,?,?,?,'new',?,?,?,?)", id, tenantId, ref, patientId, encounterId, category, channel, descriptionEnc, level, ts(slaDueAt), ts(statutoryDueAt), privacy, ts(now));
    }

    void event(UUID tenantId, UUID complaintId, String kind, String actorRef, byte[] noteEnc, Instant at) {
        jdbc.update("INSERT INTO complaint_events (tenant_id, complaint_id, kind, actor_ref, note_enc, at) VALUES (?,?,?,?,?,?)", tenantId, complaintId, kind, actorRef, noteEnc, ts(at));
    }

    List<EventRow> events(UUID tenantId, UUID complaintId) {
        return jdbc.query("SELECT id, kind, actor_ref, note_enc, at FROM complaint_events WHERE tenant_id = ? AND complaint_id = ? ORDER BY id",
                (rs, i) -> new EventRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBytes(4), rs.getTimestamp(5).toInstant()), tenantId, complaintId);
    }

    /** Locks the row for the step that follows (two staff acting at once see each other's result). */
    Optional<Row> lock(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + COLS + FROM + "WHERE c.tenant_id = ? AND c.id = ? FOR UPDATE OF c", ROW, tenantId, id).stream().findFirst();
    }

    Optional<Row> find(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + COLS + FROM + "WHERE c.tenant_id = ? AND c.id = ?", ROW, tenantId, id).stream().findFirst();
    }

    List<Row> page(UUID tenantId, String status, Integer level, Instant afterAt, UUID afterId, int limit) {
        List<Object> args = new ArrayList<>(List.of(tenantId));
        StringBuilder where = new StringBuilder("c.tenant_id = ?");
        if ("open".equals(status)) {
            where.append(" AND c.").append(OPEN);
        } else if (status != null) {
            where.append(" AND c.status = ?");
            args.add(status);
        }
        if (level != null) {
            where.append(" AND c.level = ?");
            args.add(level);
        }
        if (afterAt != null) {
            where.append(" AND (c.created_at, c.id) < (?, ?)");
            args.add(ts(afterAt));
            args.add(afterId);
        }
        return jdbc.query("SELECT " + COLS + FROM + "WHERE " + where + " ORDER BY c.created_at DESC, c.id DESC LIMIT " + limit, ROW, args.toArray());
    }

    void acknowledge(UUID tenantId, UUID id, UUID staffId, Instant at, Instant newSlaDue) {
        jdbc.update("UPDATE complaints SET acknowledged_at = COALESCE(acknowledged_at, ?), assigned_staff_id = COALESCE(assigned_staff_id, ?), status = CASE WHEN status = 'new' THEN 'in_progress' ELSE status END, "
                + "sla_due_at = ? WHERE tenant_id = ? AND id = ?", ts(at), staffId, ts(newSlaDue), tenantId, id);
    }

    void escalate(UUID tenantId, UUID id, int level, Instant slaDueAt) {
        jdbc.update("UPDATE complaints SET level = ?, status = 'escalated', sla_due_at = ? WHERE tenant_id = ? AND id = ?", level, ts(slaDueAt), tenantId, id);
    }

    void resolve(UUID tenantId, UUID id, Instant at) {
        jdbc.update("UPDATE complaints SET status = 'resolved', resolved_at = ? WHERE tenant_id = ? AND id = ?", ts(at), tenantId, id);
    }

    /** The open complaints of the bound clinic whose current level's deadline has passed, locked and skipping rows another pass holds. */
    List<Row> dueForEscalation(UUID tenantId, Instant now) {
        return jdbc.query("SELECT " + COLS + FROM + "WHERE c.tenant_id = ? AND c." + OPEN + " AND c.level < 3 AND c.sla_due_at <= ? ORDER BY c.sla_due_at, c.id FOR UPDATE OF c SKIP LOCKED",
                ROW, tenantId, ts(now));
    }

    int[] health(UUID tenantId, Instant now) {
        return jdbc.queryForObject("SELECT count(*), count(*) FILTER (WHERE sla_due_at < ?), count(*) FILTER (WHERE level >= 2), count(*) FILTER (WHERE level = 3 AND sla_due_at < ?), "
                        + "count(*) FILTER (WHERE statutory_due_at < ?) FROM complaints WHERE tenant_id = ? AND " + OPEN,
                (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5)}, ts(now), ts(now), ts(now), tenantId);
    }

    /** First name and phone for a message to the person who complained; empty when no patient or no mobile on file. */
    Optional<Contact> contact(UUID tenantId, UUID patientId) {
        if (patientId == null) {
            return Optional.empty();
        }
        return jdbc.query("SELECT name, COALESCE(phone, ''), COALESCE(preferred_language, 'en') FROM patients WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Contact(rs.getString(1), rs.getString(2), rs.getString(3)), tenantId, patientId).stream().findFirst();
    }

    record Contact(String name, String phone, String language) {
    }

    boolean patientExists(UUID tenantId, UUID patientId) {
        return !jdbc.queryForList("SELECT 1 FROM patients WHERE tenant_id = ? AND id = ?", tenantId, patientId).isEmpty();
    }
}

package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.ResultsInboxDtos;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-015: result_reviews (the clinical module owns it). Every call names the tenant; RLS is the second lock. */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
class ResultsInboxRepository {

    record Row(UUID id, UUID patientId, String sourceKind, UUID sourceId, UUID doctorId, String flag, String status, Instant ackDueAt) {
    }

    /** One list row with the keyset the cursor is built from: rk 0 = critical still to acknowledge (oldest first), then the rest newest first. */
    record Listed(ResultsInboxDtos.Item item, int rk, long ord) {
    }

    private final JdbcTemplate jdbc;

    ResultsInboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    /** null when the (result, doctor) row already exists: the consumer is at-least-once. */
    UUID insert(UUID tenantId, UUID patientId, String sourceKind, UUID sourceId, UUID doctorId, String flag, String testName, String value, Instant releasedAt, Instant ackDueAt) {
        return jdbc.query("INSERT INTO result_reviews (tenant_id, patient_id, source_kind, source_id, doctor_id, flag, test_name, value_text, released_at, ack_due_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT (tenant_id, source_kind, source_id, doctor_id) DO NOTHING RETURNING id",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, patientId, sourceKind, sourceId, doctorId, flag, testName, value, Timestamp.from(releasedAt),
                ackDueAt == null ? null : Timestamp.from(ackDueAt)).stream().findFirst().orElse(null);
    }

    Optional<Row> lock(UUID tenantId, UUID id) {
        return jdbc.query("SELECT id, patient_id, source_kind, source_id, doctor_id, flag, status, ack_due_at FROM result_reviews WHERE tenant_id = ? AND id = ? FOR UPDATE",
                (rs, i) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getObject(4, UUID.class), rs.getObject(5, UUID.class),
                        rs.getString(6), rs.getString(7), instant(rs.getTimestamp(8))), tenantId, id).stream().findFirst();
    }

    void review(UUID tenantId, UUID id, String status, UUID by, Instant at, String licence, String readBack, boolean addToNextVisit) {
        jdbc.update("UPDATE result_reviews SET status = ?, reviewed_by = ?, reviewed_at = ?, licence_no = ?, read_back = ?, add_to_next_visit = ? WHERE tenant_id = ? AND id = ?",
                status, by, Timestamp.from(at), licence, readBack, addToNextVisit, tenantId, id);
    }

    void messaged(UUID tenantId, UUID id, Instant at) {
        jdbc.update("UPDATE result_reviews SET messaged_at = ? WHERE tenant_id = ? AND id = ?", Timestamp.from(at), tenantId, id);
    }

    /** The doctor most recently on a visit of this patient, or null. */
    UUID lastTreatingDoctor(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT doctor_id FROM queue_entries WHERE tenant_id = ? AND patient_id = ? ORDER BY queue_date DESC, created_at DESC LIMIT 1",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, patientId).stream().findFirst().orElse(null);
    }

    /** Opus #10: new / critical-new counts per patient, so a caller's badge counts only the patients the caller may read. */
    record PatientCount(UUID patientId, int newCount, int criticalCount) {
    }

    List<PatientCount> countsByPatient(UUID tenantId, UUID doctorId) {
        return jdbc.query("SELECT patient_id, count(*), count(*) FILTER (WHERE flag = 'critical') FROM result_reviews WHERE tenant_id = ? AND status = 'new'"
                        + (doctorId == null ? "" : " AND doctor_id = ?") + " GROUP BY patient_id",
                (rs, i) -> new PatientCount(rs.getObject(1, UUID.class), rs.getInt(2), rs.getInt(3)),
                doctorId == null ? new Object[]{tenantId} : new Object[]{tenantId, doctorId});
    }

    /** doctorId null = the whole clinic (clinical:approve). counts = {new, critical still to acknowledge}. */
    int[] counts(UUID tenantId, UUID doctorId) {
        return jdbc.queryForObject("SELECT count(*) FILTER (WHERE status = 'new'), count(*) FILTER (WHERE status = 'new' AND flag = 'critical') "
                        + "FROM result_reviews WHERE tenant_id = ?" + (doctorId == null ? "" : " AND doctor_id = ?"),
                (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2)}, doctorId == null ? new Object[]{tenantId} : new Object[]{tenantId, doctorId});
    }

    /** filter = new | critical | all; after = the keyset of the last row of the previous page (rk, ord, id) or null. Returns up to {@code limit} rows. */
    List<Listed> list(UUID tenantId, UUID doctorId, String filter, long[] afterRkOrd, UUID afterId, int limit) {
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        StringBuilder where = new StringBuilder("r.tenant_id = ?");
        if (doctorId != null) {
            where.append(" AND r.doctor_id = ?");
            args.add(doctorId);
        }
        if ("new".equals(filter)) where.append(" AND r.status = 'new'");
        if ("critical".equals(filter)) where.append(" AND r.status = 'new' AND r.flag = 'critical'");
        String outer = "";
        if (afterRkOrd != null) {
            outer = " WHERE (x.rk, x.ord, x.id) > (?, ?, ?)";
            args.add((int) afterRkOrd[0]);
            args.add(afterRkOrd[1]);
            args.add(afterId);
        }
        args.add(limit);
        String sql = "SELECT * FROM (SELECT r.id, r.patient_id, p.name AS patient_name, r.source_kind, r.test_name, r.value_text, r.flag, r.status, r.released_at, "
                + "r.ack_due_at, r.add_to_next_visit, r.messaged_at, "
                + "CASE WHEN r.flag = 'critical' AND r.status = 'new' THEN 0 ELSE 1 END AS rk, "
                + "CASE WHEN r.flag = 'critical' AND r.status = 'new' THEN (extract(epoch FROM r.released_at) * 1000000)::bigint "
                + "ELSE -(extract(epoch FROM r.released_at) * 1000000)::bigint END AS ord "
                + "FROM result_reviews r JOIN patients p ON p.tenant_id = r.tenant_id AND p.id = r.patient_id WHERE " + where + ") x"
                + outer + " ORDER BY x.rk, x.ord, x.id LIMIT ?";
        RowMapper<Listed> map = (rs, i) -> {
            boolean open = rs.getInt("rk") == 0;
            return new Listed(new ResultsInboxDtos.Item(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getString("patient_name"),
                    rs.getString("source_kind"), rs.getString("test_name"), rs.getString("value_text"), rs.getString("flag"), rs.getString("status"),
                    instant(rs.getTimestamp("released_at")), open ? instant(rs.getTimestamp("ack_due_at")) : null, rs.getBoolean("add_to_next_visit"),
                    instant(rs.getTimestamp("messaged_at"))), rs.getInt("rk"), rs.getLong("ord"));
        };
        return jdbc.query(sql, map, args.toArray());
    }

    /** Reviewed results the doctor put on the patient's next visit: shown on the first visit created after the review. */
    List<ResultsInboxDtos.AgendaItem> agenda(UUID tenantId, UUID patientId, UUID queueEntryId) {
        return jdbc.query("SELECT r.id, r.test_name, r.flag, r.released_at FROM result_reviews r WHERE r.tenant_id = ? AND r.patient_id = ? AND r.add_to_next_visit AND r.status <> 'new' "
                        + "AND ? = (SELECT q.id FROM queue_entries q WHERE q.tenant_id = r.tenant_id AND q.patient_id = r.patient_id AND q.created_at > r.reviewed_at ORDER BY q.created_at, q.id LIMIT 1) "
                        + "ORDER BY r.released_at",
                (rs, i) -> new ResultsInboxDtos.AgendaItem(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), instant(rs.getTimestamp(4))),
                tenantId, patientId, queueEntryId);
    }
}

package com.nabd.hms.engagement;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** COM-057: SQL for feedback_responses. RLS scopes every statement to the bound clinic (visible clinics for reads). */
@Repository
class FeedbackRepository {

    record Visit(UUID patientId, UUID doctorId) {
    }

    /** One group: a doctor, or a clinic. Counts only; no patient and no comment. */
    record Group(UUID key, int promoters, int passives, int detractors) {
    }

    private final JdbcTemplate jdbc;

    FeedbackRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Visit> completedVisit(UUID tenantId, UUID entryId) {
        return jdbc.query("SELECT patient_id, doctor_id FROM queue_entries WHERE tenant_id = ? AND id = ? AND status = 'completed'",
                (rs, i) -> new Visit(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), tenantId, entryId).stream().findFirst();
    }

    /** One answer per visit: false when the visit was already answered. */
    boolean insert(UUID id, UUID tenantId, UUID encounterId, Visit v, int score, String category, byte[] commentEnc, boolean wantsCallback) {
        return jdbc.update("INSERT INTO feedback_responses (id, tenant_id, encounter_id, patient_id, doctor_id, score, category, comment_enc, wants_callback) "
                + "VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT (tenant_id, encounter_id) DO NOTHING",
                id, tenantId, encounterId, v.patientId(), v.doctorId(), score, category, commentEnc, wantsCallback) == 1;
    }

    /** NPS buckets per doctor (byDoctor) or per clinic; doctorOnly narrows to one doctor's own answers. */
    List<Group> groups(boolean byDoctor, Instant from, Instant to, UUID doctorOnly) {
        String key = byDoctor ? "doctor_id" : "tenant_id";
        return jdbc.query("SELECT " + key + ", count(*) FILTER (WHERE score >= 9), count(*) FILTER (WHERE score BETWEEN 7 AND 8), count(*) FILTER (WHERE score <= 6) "
                + "FROM feedback_responses WHERE created_at >= ? AND created_at < ? AND (?::uuid IS NULL OR doctor_id = ?::uuid) GROUP BY " + key + " ORDER BY " + key,
                (rs, i) -> new Group(rs.getObject(1, UUID.class), rs.getInt(2), rs.getInt(3), rs.getInt(4)),
                Timestamp.from(from), Timestamp.from(to), doctorOnly, doctorOnly);
    }

    /** Category taps among the answers in the window. */
    List<java.util.Map.Entry<String, Integer>> categories(Instant from, Instant to, UUID doctorOnly) {
        return jdbc.query("SELECT category, count(*) FROM feedback_responses WHERE category IS NOT NULL AND created_at >= ? AND created_at < ? "
                + "AND (?::uuid IS NULL OR doctor_id = ?::uuid) GROUP BY category ORDER BY category",
                (rs, i) -> java.util.Map.entry(rs.getString(1), rs.getInt(2)), Timestamp.from(from), Timestamp.from(to), doctorOnly, doctorOnly);
    }
}

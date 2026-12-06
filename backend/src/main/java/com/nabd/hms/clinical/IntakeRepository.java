package com.nabd.hms.clinical;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** COM-047: SQL for visit_intake_settings, visit_intake_offers and visit_intake_submissions. RLS scopes every statement to the bound clinic. */
@Repository
class IntakeRepository {

    record Due(UUID appointmentId, UUID patientId, UUID doctorId, Instant start) {
    }

    record Offer(UUID id, UUID appointmentId, UUID patientId) {
    }

    record Submission(UUID id, UUID appointmentId, UUID patientId, byte[] answersEnc, List<UUID> mediaRefs, Instant submittedAt, UUID reviewedBy, Instant reviewedAt) {
    }

    private final JdbcTemplate jdbc;

    IntakeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    boolean enabled(UUID tenantId) {
        return jdbc.query("SELECT enabled FROM visit_intake_settings WHERE tenant_id = ?", (rs, i) -> rs.getBoolean(1), tenantId).stream().findFirst().orElse(false);
    }

    void setEnabled(UUID tenantId, boolean enabled, UUID staffId, Instant now) {
        jdbc.update("""
                INSERT INTO visit_intake_settings (tenant_id, enabled, updated_by, updated_at) VALUES (?,?,?,?)
                ON CONFLICT (tenant_id) DO UPDATE SET enabled = EXCLUDED.enabled, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at""",
                tenantId, enabled, staffId, Timestamp.from(now));
    }

    /** Booked visits that start after {@code from} and have no offer yet; oldest start first. */
    List<Due> due(UUID tenantId, Instant from, int limit) {
        return jdbc.query("""
                SELECT a.id, a.patient_id, a.doctor_id, a.start_time FROM appointments a
                 WHERE a.tenant_id = ? AND a.status = 'scheduled' AND a.start_time > ?
                   AND NOT EXISTS (SELECT 1 FROM visit_intake_offers o WHERE o.tenant_id = a.tenant_id AND o.appointment_id = a.id)
                   AND NOT EXISTS (SELECT 1 FROM visit_intake_submissions s WHERE s.tenant_id = a.tenant_id AND s.appointment_id = a.id)
                 ORDER BY a.start_time LIMIT ?""",
                (rs, i) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getTimestamp(4).toInstant()), tenantId, Timestamp.from(from), limit);
    }

    Optional<UUID> insertOffer(UUID tenantId, UUID appointmentId, UUID patientId, byte[] tokenHash, Instant expiresAt) {
        return jdbc.query("INSERT INTO visit_intake_offers (tenant_id, appointment_id, patient_id, token_hash, expires_at) VALUES (?,?,?,?,?) "
                + "ON CONFLICT (tenant_id, appointment_id) DO NOTHING RETURNING id", (rs, i) -> rs.getObject(1, UUID.class),
                tenantId, appointmentId, patientId, tokenHash, Timestamp.from(expiresAt)).stream().findFirst();
    }

    void setOfferRequest(UUID offerId, UUID requestId) {
        jdbc.update("UPDATE visit_intake_offers SET request_id = ? WHERE id = ?", requestId, offerId);
    }

    /** The offer was never delivered (no consent, say): no later tap can use it. */
    void spend(UUID offerId, Instant now) {
        jdbc.update("UPDATE visit_intake_offers SET consumed_at = ? WHERE id = ? AND consumed_at IS NULL", Timestamp.from(now), offerId);
    }

    /** An unused, unexpired offer whose appointment is still booked. */
    Optional<Offer> openOffer(UUID tenantId, byte[] tokenHash, Instant now) {
        return jdbc.query("""
                SELECT o.id, o.appointment_id, o.patient_id FROM visit_intake_offers o JOIN appointments a ON a.id = o.appointment_id AND a.tenant_id = o.tenant_id
                 WHERE o.tenant_id = ? AND o.token_hash = ? AND o.consumed_at IS NULL AND o.expires_at > ? AND a.status = 'scheduled'""",
                (rs, i) -> new Offer(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class)),
                tenantId, tokenHash, Timestamp.from(now)).stream().findFirst();
    }

    /** First caller wins; a second or concurrent use of the same token gets false. */
    boolean consume(UUID offerId, Instant now) {
        return jdbc.update("UPDATE visit_intake_offers SET consumed_at = ? WHERE id = ? AND consumed_at IS NULL", Timestamp.from(now), offerId) == 1;
    }

    void insertSubmission(UUID id, UUID tenantId, UUID appointmentId, UUID patientId, byte[] answersEnc, List<UUID> mediaRefs, Instant now) {
        jdbc.update("INSERT INTO visit_intake_submissions (id, tenant_id, appointment_id, patient_id, answers_enc, media_refs, submitted_at) VALUES (?,?,?,?,?,?::uuid[],?)",
                id, tenantId, appointmentId, patientId, answersEnc, mediaRefs.stream().map(UUID::toString).toArray(String[]::new), Timestamp.from(now));
    }

    List<Submission> forPatient(UUID tenantId, UUID patientId, int limit) {
        return jdbc.query("SELECT id, appointment_id, patient_id, answers_enc, media_refs, submitted_at, reviewed_by, reviewed_at FROM visit_intake_submissions "
                + "WHERE tenant_id = ? AND patient_id = ? ORDER BY submitted_at DESC LIMIT ?", (rs, i) -> map(rs), tenantId, patientId, limit);
    }

    Optional<Submission> find(UUID tenantId, UUID id) {
        return jdbc.query("SELECT id, appointment_id, patient_id, answers_enc, media_refs, submitted_at, reviewed_by, reviewed_at FROM visit_intake_submissions "
                + "WHERE tenant_id = ? AND id = ?", (rs, i) -> map(rs), tenantId, id).stream().findFirst();
    }

    void markReviewed(UUID id, UUID staffId, Instant now) {
        jdbc.update("UPDATE visit_intake_submissions SET reviewed_by = COALESCE(reviewed_by, ?), reviewed_at = COALESCE(reviewed_at, ?) WHERE id = ?",
                staffId, Timestamp.from(now), id);
    }

    private static Submission map(java.sql.ResultSet rs) throws java.sql.SQLException {
        Array a = rs.getArray(5);
        List<UUID> refs = a == null ? List.of() : java.util.Arrays.stream((Object[]) a.getArray()).map(o -> (UUID) o).toList();
        Timestamp reviewed = rs.getTimestamp(8);
        return new Submission(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getBytes(4), refs,
                rs.getTimestamp(6).toInstant(), rs.getObject(7, UUID.class), reviewed == null ? null : reviewed.toInstant());
    }
}

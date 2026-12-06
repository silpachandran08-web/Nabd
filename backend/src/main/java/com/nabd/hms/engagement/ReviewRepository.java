package com.nabd.hms.engagement;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** COM-056: SQL for engagement_settings and review_requests. RLS scopes every statement to the bound clinic. */
@Repository
class ReviewRepository {

    record Settings(String url, int delayMin, int capMonths, boolean gating, Instant ackAt) {
        static final Settings DEFAULTS = new Settings(null, 120, 6, false, null);
    }

    private final JdbcTemplate jdbc;

    ReviewRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Settings settings(UUID tenantId) {
        return jdbc.query("SELECT google_review_url, review_delay_min, review_cap_months, review_gating_enabled, gating_ack_at FROM engagement_settings WHERE tenant_id = ?",
                (rs, i) -> new Settings(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getBoolean(4),
                        rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()), tenantId).stream().findFirst().orElse(Settings.DEFAULTS);
    }

    void upsert(UUID tenantId, UUID staffId, Settings s, UUID ackBy) {
        jdbc.update("""
                INSERT INTO engagement_settings (tenant_id, google_review_url, review_delay_min, review_cap_months, review_gating_enabled, gating_ack_by, gating_ack_at, updated_by, updated_at)
                VALUES (?,?,?,?,?,?,?,?, now())
                ON CONFLICT (tenant_id) DO UPDATE SET google_review_url = EXCLUDED.google_review_url, review_delay_min = EXCLUDED.review_delay_min,
                  review_cap_months = EXCLUDED.review_cap_months, review_gating_enabled = EXCLUDED.review_gating_enabled,
                  gating_ack_by = EXCLUDED.gating_ack_by, gating_ack_at = EXCLUDED.gating_ack_at, updated_by = EXCLUDED.updated_by, updated_at = now()""",
                tenantId, s.url(), s.delayMin(), s.capMonths(), s.gating(), ackBy, s.ackAt() == null ? null : Timestamp.from(s.ackAt()), staffId);
    }

    /** The visit's patient, only for a completed visit. */
    Optional<UUID> completedVisitPatient(UUID tenantId, UUID entryId) {
        return jdbc.query("SELECT patient_id FROM queue_entries WHERE tenant_id = ? AND id = ? AND status = 'completed'",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, entryId).stream().findFirst();
    }

    /** A request for this patient was scheduled at or after the instant (the cap window). */
    boolean askedSince(UUID tenantId, UUID patientId, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM review_requests WHERE tenant_id = ? AND patient_id = ? AND sent_at >= ?)",
                Boolean.class, tenantId, patientId, Timestamp.from(since)));
    }

    /** One request per visit; a redelivered event finds it (empty result). */
    Optional<UUID> insert(UUID tenantId, UUID encounterId, UUID patientId, Instant sendAt) {
        return jdbc.query("INSERT INTO review_requests (tenant_id, encounter_id, patient_id, sent_at) VALUES (?,?,?,?) "
                + "ON CONFLICT (tenant_id, encounter_id) DO NOTHING RETURNING id", (rs, i) -> rs.getObject(1, UUID.class),
                tenantId, encounterId, patientId, Timestamp.from(sendAt)).stream().findFirst();
    }

    void delete(UUID id) {
        jdbc.update("DELETE FROM review_requests WHERE id = ?", id);
    }

    void setRequest(UUID id, UUID requestId) {
        jdbc.update("UPDATE review_requests SET request_id = ? WHERE id = ?", requestId, id);
    }
}

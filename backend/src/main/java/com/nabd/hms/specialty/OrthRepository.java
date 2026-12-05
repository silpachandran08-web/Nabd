package com.nabd.hms.specialty;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-055: X-ray review (visit_media) and immobilisations (tenant RLS). */
@Repository
class OrthRepository {

    record MediaRow(UUID id, UUID patientId, UUID queueEntryId, String kind, Instant reviewedAt) {
    }

    record PendingXray(UUID mediaId, UUID patientId, String patientName, UUID queueEntryId, Instant attachedAt) {
    }

    record CastRow(UUID id, UUID patientId, String patientName, UUID queueEntryId, String site, String side, String kind, LocalDate appliedOn,
                   LocalDate removalDueOn) {
    }

    private final JdbcTemplate jdbc;

    OrthRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<MediaRow> media(UUID tenantId, UUID mediaId) {
        return jdbc.query("SELECT id, patient_id, queue_entry_id, kind, reviewed_at FROM visit_media WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new MediaRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4),
                        rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()), tenantId, mediaId).stream().findFirst();
    }

    /** Signs the image off once: zero rows when someone else did first (the caller answers 409). */
    boolean markReviewed(UUID tenantId, UUID mediaId, UUID staffId, Instant at, String finding) {
        return jdbc.update("UPDATE visit_media SET reviewed_by = ?, reviewed_at = ?, review_finding = ? WHERE tenant_id = ? AND id = ? AND reviewed_at IS NULL",
                staffId, Timestamp.from(at), finding, tenantId, mediaId) == 1;
    }

    List<PendingXray> pendingXrays(UUID tenantId) {
        return jdbc.query("SELECT m.id, m.patient_id, p.name, m.queue_entry_id, m.created_at FROM visit_media m JOIN patients p ON p.tenant_id = m.tenant_id AND p.id = m.patient_id "
                + "WHERE m.tenant_id = ? AND m.kind = 'xray' AND m.reviewed_at IS NULL ORDER BY m.created_at, m.id LIMIT 200",
                (rs, i) -> new PendingXray(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getObject(4, UUID.class),
                        rs.getTimestamp(5).toInstant()), tenantId);
    }

    UUID insertImmobilisation(UUID tenantId, UUID patientId, UUID queueEntryId, String site, String side, String kind, String mechanism, String classification,
                              LocalDate appliedOn, LocalDate removalDueOn, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO immobilisations (tenant_id, patient_id, queue_entry_id, site, side, kind, mechanism, classification, applied_on, removal_due_on, recorded_by) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?) RETURNING id", UUID.class, tenantId, patientId, queueEntryId, site, side, kind, mechanism, classification,
                Date.valueOf(appliedOn), Date.valueOf(removalDueOn), staffId);
    }

    /** Locks the row so two removals serialise; the patient id comes back for the read-scope check. */
    Optional<UUID> openPatient(UUID tenantId, UUID id) {
        return jdbc.query("SELECT patient_id FROM immobilisations WHERE tenant_id = ? AND id = ? AND removed_on IS NULL FOR UPDATE",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, id).stream().findFirst();
    }

    boolean exists(UUID tenantId, UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM immobilisations WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, id));
    }

    void markRemoved(UUID tenantId, UUID id, LocalDate on) {
        jdbc.update("UPDATE immobilisations SET removed_on = ? WHERE tenant_id = ? AND id = ?", Date.valueOf(on), tenantId, id);
    }

    List<CastRow> castRemovals(UUID tenantId, LocalDate from, LocalDate to) {
        return jdbc.query("SELECT i.id, i.patient_id, p.name, i.queue_entry_id, i.site, i.side, i.kind, i.applied_on, i.removal_due_on FROM immobilisations i "
                + "JOIN patients p ON p.tenant_id = i.tenant_id AND p.id = i.patient_id "
                + "WHERE i.tenant_id = ? AND i.removed_on IS NULL AND i.removal_due_on BETWEEN ? AND ? ORDER BY i.removal_due_on, i.id LIMIT 500",
                (rs, i) -> new CastRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getObject(4, UUID.class), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getDate(8).toLocalDate(), rs.getDate(9).toLocalDate()), tenantId, Date.valueOf(from), Date.valueOf(to));
    }
}

package com.nabd.hms.specialty;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-054: audiograms and visit_media (tenant RLS). */
@Repository
class EntRepository {

    record AudiogramRow(UUID id, String thresholdsJson, Instant recordedAt) {
    }

    record MediaRow(UUID id, UUID patientId, UUID queueEntryId, UUID uploadId, String kind, String note, Instant reviewedAt, Instant createdAt) {
    }

    private static final String MEDIA = "SELECT id, patient_id, queue_entry_id, upload_id, kind, note, reviewed_at, created_at FROM visit_media ";

    private final JdbcTemplate jdbc;

    EntRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Locks the visit's audiogram so two concurrent saves serialise. */
    Optional<AudiogramRow> audiogramForUpdate(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT id, thresholds::text, recorded_at FROM audiograms WHERE tenant_id = ? AND queue_entry_id = ? FOR UPDATE",
                (rs, i) -> new AudiogramRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3).toInstant()), tenantId, queueEntryId)
                .stream().findFirst();
    }

    Optional<AudiogramRow> audiogram(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT id, thresholds::text, recorded_at FROM audiograms WHERE tenant_id = ? AND queue_entry_id = ?",
                (rs, i) -> new AudiogramRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3).toInstant()), tenantId, queueEntryId)
                .stream().findFirst();
    }

    UUID upsertAudiogram(UUID tenantId, UUID patientId, UUID queueEntryId, String thresholdsJson, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO audiograms (tenant_id, patient_id, queue_entry_id, thresholds, recorded_by) VALUES (?, ?, ?, ?::jsonb, ?) "
                + "ON CONFLICT (tenant_id, queue_entry_id) DO UPDATE SET thresholds = EXCLUDED.thresholds, recorded_by = EXCLUDED.recorded_by, "
                + "recorded_at = now() RETURNING id", UUID.class, tenantId, patientId, queueEntryId, thresholdsJson, staffId);
    }

    Optional<MediaRow> mediaByUpload(UUID tenantId, UUID uploadId) {
        return jdbc.query(MEDIA + "WHERE tenant_id = ? AND upload_id = ?", EntRepository::media, tenantId, uploadId).stream().findFirst();
    }

    UUID insertMedia(UUID tenantId, UUID patientId, UUID queueEntryId, UUID uploadId, String kind, String note, UUID staffId, Instant at) {
        return jdbc.queryForObject("INSERT INTO visit_media (tenant_id, patient_id, queue_entry_id, upload_id, kind, note, created_by, created_at) "
                + "VALUES (?,?,?,?,?,?,?,?) RETURNING id", UUID.class, tenantId, patientId, queueEntryId, uploadId, kind, note, staffId, Timestamp.from(at));
    }

    List<MediaRow> media(UUID tenantId, UUID queueEntryId) {
        return jdbc.query(MEDIA + "WHERE tenant_id = ? AND queue_entry_id = ? ORDER BY created_at, id", EntRepository::media, tenantId, queueEntryId);
    }

    private static MediaRow media(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new MediaRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                rs.getString(5), rs.getString(6), rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant(), rs.getTimestamp(8).toInstant());
    }
}

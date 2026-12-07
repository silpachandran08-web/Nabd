package com.nabd.hms.clinical;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** CLN-059: SQL for teleconsult_sessions. RLS scopes every statement to the bound clinic. */
@Repository
class TeleRepository {

    record Session(UUID id, UUID patientId, UUID queueEntryId, UUID doctorId, UUID bookingRef, Instant startsAt, String partner, String roomRef,
                   boolean firstConsult, String identityMethod, String idType, String consentKind, boolean recordingConsent, String modality,
                   Instant checksAt, byte[] linkHash, Instant linkExpiresAt, Instant deviceCheckAt, Instant startedAt, Instant endedAt, Integer durationSeconds) {
        boolean checksComplete() {
            return checksAt != null;
        }
    }

    private static final String COLS = "id, patient_id, queue_entry_id, doctor_id, booking_ref, starts_at, partner, room_ref, first_consult, identity_method, id_type, " +
            "consent_kind, recording_consent, modality, checks_at, link_hash, link_expires_at, device_check_at, started_at, ended_at, duration_seconds";

    private final JdbcTemplate jdbc;

    TeleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant at(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static final org.springframework.jdbc.core.RowMapper<Session> MAP = (rs, i) -> new Session(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class),
            rs.getObject("queue_entry_id", UUID.class), rs.getObject("doctor_id", UUID.class), rs.getObject("booking_ref", UUID.class), at(rs.getTimestamp("starts_at")),
            rs.getString("partner"), rs.getString("room_ref"), rs.getBoolean("first_consult"), rs.getString("identity_method"), rs.getString("id_type"),
            rs.getString("consent_kind"), rs.getBoolean("recording_consent"), rs.getString("modality"), at(rs.getTimestamp("checks_at")), rs.getBytes("link_hash"),
            at(rs.getTimestamp("link_expires_at")), at(rs.getTimestamp("device_check_at")), at(rs.getTimestamp("started_at")), at(rs.getTimestamp("ended_at")),
            (Integer) rs.getObject("duration_seconds"));

    Optional<Session> byEntry(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT " + COLS + " FROM teleconsult_sessions WHERE tenant_id = ? AND queue_entry_id = ?", MAP, tenantId, queueEntryId).stream().findFirst();
    }

    Optional<Session> byLink(byte[] hash) {
        return jdbc.query("SELECT " + COLS + " FROM teleconsult_sessions WHERE link_hash = ?", MAP, (Object) hash).stream().findFirst();
    }

    /** First call for a visit creates the row; later calls change nothing. */
    void ensure(UUID tenantId, UUID patientId, UUID queueEntryId, UUID doctorId, UUID bookingRef, Instant startsAt, boolean firstConsult) {
        jdbc.update("INSERT INTO teleconsult_sessions (tenant_id, patient_id, queue_entry_id, doctor_id, booking_ref, starts_at, first_consult) VALUES (?,?,?,?,?,?,?) " +
                "ON CONFLICT (tenant_id, queue_entry_id) DO NOTHING", tenantId, patientId, queueEntryId, doctorId, bookingRef, startsAt == null ? null : Timestamp.from(startsAt), firstConsult);
    }

    /** Only before the call starts. @return rows changed */
    int recordChecks(UUID tenantId, UUID queueEntryId, String method, String idType, String consent, boolean recording, String modality, UUID by, Instant now, boolean firstConsult) {
        return jdbc.update("UPDATE teleconsult_sessions SET identity_method = ?, id_type = ?, consent_kind = ?, recording_consent = ?, modality = ?, checks_at = ?, checks_by = ?, " +
                        "first_consult = ? WHERE tenant_id = ? AND queue_entry_id = ? AND started_at IS NULL",
                method, idType, consent, recording, modality, Timestamp.from(now), by, firstConsult, tenantId, queueEntryId);
    }

    void setRoom(UUID tenantId, UUID queueEntryId, String partner, String roomRef) {
        jdbc.update("UPDATE teleconsult_sessions SET partner = ?, room_ref = ? WHERE tenant_id = ? AND queue_entry_id = ? AND room_ref IS NULL", partner, roomRef, tenantId, queueEntryId);
    }

    void markStarted(UUID tenantId, UUID queueEntryId, Instant now) {
        jdbc.update("UPDATE teleconsult_sessions SET started_at = ? WHERE tenant_id = ? AND queue_entry_id = ? AND started_at IS NULL", Timestamp.from(now), tenantId, queueEntryId);
    }

    void setLink(UUID tenantId, UUID queueEntryId, byte[] hash, Instant expiresAt) {
        jdbc.update("UPDATE teleconsult_sessions SET link_hash = ?, link_expires_at = ? WHERE tenant_id = ? AND queue_entry_id = ?", hash, Timestamp.from(expiresAt), tenantId, queueEntryId);
    }

    void markDeviceChecked(UUID id, Instant now) {
        jdbc.update("UPDATE teleconsult_sessions SET device_check_at = COALESCE(device_check_at, ?) WHERE id = ?", Timestamp.from(now), id);
    }

    /** @return rows changed (0 when it already ended) */
    int end(UUID tenantId, UUID queueEntryId, Instant now, int seconds) {
        return jdbc.update("UPDATE teleconsult_sessions SET ended_at = ?, duration_seconds = ? WHERE tenant_id = ? AND queue_entry_id = ? AND started_at IS NOT NULL AND ended_at IS NULL",
                Timestamp.from(now), seconds, tenantId, queueEntryId);
    }

    String region(UUID tenantId) {
        return jdbc.query("SELECT region_code FROM tenants WHERE id = ?", (rs, i) -> rs.getString(1), tenantId).stream().findFirst().orElse(null);
    }
}

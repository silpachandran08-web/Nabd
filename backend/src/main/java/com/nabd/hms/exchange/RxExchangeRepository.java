package com.nabd.hms.exchange;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** CLN-028: SQL of rx_exchange_submissions (written only here) and one read of hie_opt_outs (PHL-051, same module). Every statement names tenant_id. */
@Repository
class RxExchangeRepository {

    /** @param careContext the visit's encounter: the ABDM care-context reference; @param bundleSha256 null until a bundle was built for it */
    record Submission(UUID id, UUID prescriptionId, UUID queueEntryId, UUID patientId, UUID careContext, int attempts, String bundleSha256) {
    }

    private final JdbcTemplate jdbc;

    RxExchangeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    String clinicName(UUID tenant) {
        return jdbc.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tenant);
    }

    /** The submission's status of one prescription, null when there is none. */
    String status(UUID tenant, UUID prescriptionId) {
        return jdbc.query("SELECT status FROM rx_exchange_submissions WHERE tenant_id = ? AND prescription_id = ?", (rs, i) -> rs.getString(1), tenant, prescriptionId)
                .stream().findFirst().orElse(null);
    }

    boolean optedOut(UUID tenant, UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM hie_opt_outs WHERE tenant_id = ? AND patient_id = ?)", Boolean.class, tenant, patientId));
    }

    /** True when a row was inserted; (tenant, prescription) is unique, so a redelivered event adds nothing. */
    boolean insert(UUID tenant, UUID prescriptionId, UUID queueEntryId, UUID patientId, UUID careContext, String status, String reason, Instant now) {
        return jdbc.update("INSERT INTO rx_exchange_submissions (tenant_id, prescription_id, queue_entry_id, patient_id, care_context, status, last_error, next_attempt_at) "
                        + "VALUES (?,?,?,?,?,?,?,?) ON CONFLICT (tenant_id, prescription_id) DO NOTHING",
                tenant, prescriptionId, queueEntryId, patientId, careContext, status, reason, Timestamp.from(now)) > 0;
    }

    /** Takes the due rows (pending, failed, or a claim never finished) for one worker: attempts + 1 and a lease before anyone else may take them again. */
    List<Submission> claim(UUID tenant, Instant now, Instant leaseUntil, int maxAttempts, int limit) {
        jdbc.update("UPDATE rx_exchange_submissions SET status = 'dead', updated_at = ? WHERE tenant_id = ? AND status IN ('pending','failed','sending') "
                + "AND next_attempt_at <= ? AND attempts >= ?", Timestamp.from(now), tenant, Timestamp.from(now), maxAttempts);
        return jdbc.query("UPDATE rx_exchange_submissions s SET status = 'sending', attempts = s.attempts + 1, next_attempt_at = ?, updated_at = ? "
                        + "WHERE s.id IN (SELECT id FROM rx_exchange_submissions WHERE tenant_id = ? AND status IN ('pending','failed','sending') AND next_attempt_at <= ? "
                        + "AND attempts < ? ORDER BY next_attempt_at, id LIMIT ? FOR UPDATE SKIP LOCKED) AND s.tenant_id = ? "
                        + "RETURNING s.id, s.prescription_id, s.queue_entry_id, s.patient_id, s.care_context, s.attempts, s.bundle_sha256",
                (rs, i) -> new Submission(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                        rs.getObject(5, UUID.class), rs.getInt(6), rs.getString(7)),
                Timestamp.from(leaseUntil), Timestamp.from(now), tenant, Timestamp.from(now), maxAttempts, limit, tenant);
    }

    void setBundleHash(UUID tenant, UUID id, String sha256, Instant now) {
        jdbc.update("UPDATE rx_exchange_submissions SET bundle_sha256 = ?, updated_at = ? WHERE tenant_id = ? AND id = ?", sha256, Timestamp.from(now), tenant, id);
    }

    void markSent(UUID tenant, UUID id, String externalRef, Instant now) {
        jdbc.update("UPDATE rx_exchange_submissions SET status = 'sent', external_ref = COALESCE(?, external_ref), last_error = NULL, sent_at = ?, updated_at = ? WHERE tenant_id = ? AND id = ?",
                externalRef, Timestamp.from(now), Timestamp.from(now), tenant, id);
    }

    /** Back for a retry (or dead once the attempts are used up); the error is a short code, never message content. */
    void markFailed(UUID tenant, UUID id, String error, Instant retryAt, boolean dead, Instant now) {
        jdbc.update("UPDATE rx_exchange_submissions SET status = ?, last_error = ?, next_attempt_at = ?, updated_at = ? WHERE tenant_id = ? AND id = ?",
                dead ? "dead" : "failed", error, Timestamp.from(retryAt), Timestamp.from(now), tenant, id);
    }

    void markSkipped(UUID tenant, UUID id, String reason, Instant now) {
        jdbc.update("UPDATE rx_exchange_submissions SET status = 'skipped', last_error = ?, updated_at = ? WHERE tenant_id = ? AND id = ?", reason, Timestamp.from(now), tenant, id);
    }
}

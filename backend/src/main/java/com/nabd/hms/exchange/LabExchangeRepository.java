package com.nabd.hms.exchange;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PHL-051: SQL of the lab exchange (lab_exchange_submissions, hie_connections, hie_opt_outs: all written only here) plus one read of lab_reports. Every statement names tenant_id. */
@Repository
class LabExchangeRepository {

    /** @param patientId the report's patient; the lab order's encounter is the ABDM care-context reference */
    record Report(UUID id, UUID orderId, UUID patientId, int version, String status, boolean sensitive, UUID careContext) {
    }

    /** @param facilityCode MSH-4 of the HL7 message (null for abdm) */
    record Submission(UUID id, UUID reportId, UUID patientId, int reportVersion, String target, int attempts, String externalRef, String facilityCode) {
    }

    private final JdbcTemplate jdbc;

    LabExchangeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Report> report(UUID tenant, UUID reportId) {
        return jdbc.query("SELECT r.id, r.order_id, r.patient_id, r.version, r.status, r.sensitive, COALESCE(o.encounter_id, o.id) AS care_context FROM lab_reports r "
                        + "JOIN lab_orders o ON o.tenant_id = r.tenant_id AND o.id = r.order_id WHERE r.tenant_id = ? AND r.id = ?",
                (rs, i) -> new Report(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class), rs.getObject("patient_id", UUID.class),
                        rs.getInt("version"), rs.getString("status"), rs.getBoolean("sensitive"), rs.getObject("care_context", UUID.class)), tenant, reportId)
                .stream().findFirst();
    }

    boolean optedOut(UUID tenant, UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM hie_opt_outs WHERE tenant_id = ? AND patient_id = ?)", Boolean.class, tenant, patientId));
    }

    /** The enabled HL7 connections of the clinic, as target -> facility code. */
    List<String[]> connections(UUID tenant) {
        return jdbc.query("SELECT target, facility_code FROM hie_connections WHERE tenant_id = ? AND enabled ORDER BY target",
                (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, tenant);
    }

    /** True when a row was inserted; the (report, target) pair is unique, so a redelivered event adds nothing. */
    boolean insert(UUID tenant, Report r, String target, String status, String externalRef, String reason, Instant now) {
        return jdbc.update("INSERT INTO lab_exchange_submissions (tenant_id, report_id, patient_id, report_version, target, status, external_ref, last_error, next_attempt_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT (tenant_id, report_id, target) DO NOTHING",
                tenant, r.id(), r.patientId(), r.version(), target, status, externalRef, reason, Timestamp.from(now)) > 0;
    }

    /** Takes the due rows (pending, failed, or a claim that was never finished) for one worker: attempts + 1, a lease before anyone else may take them again. */
    List<Submission> claim(UUID tenant, Instant now, Instant leaseUntil, int maxAttempts, int limit) {
        jdbc.update("UPDATE lab_exchange_submissions SET status = 'dead', updated_at = ? WHERE tenant_id = ? AND status IN ('pending','failed','sending') "
                + "AND next_attempt_at <= ? AND attempts >= ?", Timestamp.from(now), tenant, Timestamp.from(now), maxAttempts);
        return jdbc.query("UPDATE lab_exchange_submissions s SET status = 'sending', attempts = s.attempts + 1, next_attempt_at = ?, updated_at = ? "
                        + "WHERE s.id IN (SELECT id FROM lab_exchange_submissions WHERE tenant_id = ? AND status IN ('pending','failed','sending') AND next_attempt_at <= ? "
                        + "AND attempts < ? ORDER BY next_attempt_at, id LIMIT ? FOR UPDATE SKIP LOCKED) AND s.tenant_id = ? "
                        + "RETURNING s.id, s.report_id, s.patient_id, s.report_version, s.target, s.attempts, s.external_ref, "
                        + "(SELECT c.facility_code FROM hie_connections c WHERE c.tenant_id = s.tenant_id AND c.target = s.target) AS facility_code",
                (rs, i) -> new Submission(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getInt(4), rs.getString(5),
                        rs.getInt(6), rs.getString(7), rs.getString(8)),
                Timestamp.from(leaseUntil), Timestamp.from(now), tenant, Timestamp.from(now), maxAttempts, limit, tenant);
    }

    void markSent(UUID tenant, UUID id, String externalRef, Instant now) {
        jdbc.update("UPDATE lab_exchange_submissions SET status = 'sent', external_ref = COALESCE(?, external_ref), last_error = NULL, sent_at = ?, updated_at = ? WHERE tenant_id = ? AND id = ?",
                externalRef, Timestamp.from(now), Timestamp.from(now), tenant, id);
    }

    /** Back for a retry (or dead once the attempts are used up); the error is a short code, never message content. */
    void markFailed(UUID tenant, UUID id, String error, Instant retryAt, boolean dead, Instant now) {
        jdbc.update("UPDATE lab_exchange_submissions SET status = ?, last_error = ?, next_attempt_at = ?, updated_at = ? WHERE tenant_id = ? AND id = ?",
                dead ? "dead" : "failed", error, Timestamp.from(retryAt), Timestamp.from(now), tenant, id);
    }

    void markSkipped(UUID tenant, UUID id, String reason, Instant now) {
        jdbc.update("UPDATE lab_exchange_submissions SET status = 'skipped', last_error = ?, updated_at = ? WHERE tenant_id = ? AND id = ?", reason, Timestamp.from(now), tenant, id);
    }
}

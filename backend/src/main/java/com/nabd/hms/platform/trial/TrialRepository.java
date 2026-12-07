package com.nabd.hms.platform.trial;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class TrialRepository {

    record Signup(UUID id, String region, String status, String otpHash, int otpAttempts, Instant createdAt, UUID jobId, String clinicName, String specialty, String edition) {
    }

    private final JdbcTemplate jdbc;

    TrialRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Signup times from this IP since {@code since}, oldest first. */
    List<Instant> ipAttempts(String ipHash, Instant since) {
        return jdbc.query("SELECT created_at FROM master.trial_signups WHERE ip_hash = ? AND created_at >= ? ORDER BY created_at",
                (rs, i) -> rs.getTimestamp(1).toInstant(), ipHash, Timestamp.from(since));
    }

    boolean verifiedSince(String mobileHash, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM master.trial_signups WHERE mobile_hash = ? AND created_at >= ? " +
                "AND status IN ('verified','provisioning','ready'))", Boolean.class, mobileHash, Timestamp.from(since)));
    }

    boolean otpSentSince(String mobileHash, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM master.trial_signups WHERE mobile_hash = ? AND created_at >= ?)",
                Boolean.class, mobileHash, Timestamp.from(since)));
    }

    /** Send times for this mobile since {@code since}, oldest first (each sign-up row is one OTP send). */
    List<Instant> otpSends(String mobileHash, Instant since) {
        return jdbc.query("SELECT created_at FROM master.trial_signups WHERE mobile_hash = ? AND created_at >= ? ORDER BY created_at",
                (rs, i) -> rs.getTimestamp(1).toInstant(), mobileHash, Timestamp.from(since));
    }

    void insert(UUID id, String mobileHash, String ipHash, String market, String region, String clinicName, String specialty, String edition, String otpHash, Instant now) {
        jdbc.update("INSERT INTO master.trial_signups (id, mobile_hash, ip_hash, market, region, clinic_name, specialty, edition, otp_hash, created_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                id, mobileHash, ipHash, market, region, clinicName, specialty, edition, otpHash, Timestamp.from(now));
    }

    void setClaimHash(UUID id, String claimHash) {
        jdbc.update("UPDATE master.trial_signups SET claim_hash = ? WHERE id = ?", claimHash, id);
    }

    Optional<Signup> find(UUID id) {
        return jdbc.query("SELECT id, region, status, otp_hash, otp_attempts, created_at, job_id, clinic_name, specialty, edition FROM master.trial_signups WHERE id = ? FOR UPDATE",
                (rs, i) -> new Signup(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5),
                        rs.getTimestamp(6).toInstant(), rs.getString(7) == null ? null : UUID.fromString(rs.getString(7)), rs.getString(8), rs.getString(9), rs.getString(10)), id).stream().findFirst();
    }

    void failedAttempt(UUID id) {
        jdbc.update("UPDATE master.trial_signups SET otp_attempts = otp_attempts + 1 WHERE id = ?", id);
    }

    void markVerified(UUID id) {
        jdbc.update("UPDATE master.trial_signups SET status = 'verified', otp_hash = NULL WHERE id = ?", id);
    }

    void markProvisioning(UUID id, UUID jobId) {
        jdbc.update("UPDATE master.trial_signups SET status = 'provisioning', job_id = ? WHERE id = ?", jobId, id);
    }

    void markReady(UUID id) {
        jdbc.update("UPDATE master.trial_signups SET status = 'ready' WHERE id = ? AND status = 'provisioning'", id);
    }

    void markExpired(UUID id) {
        jdbc.update("UPDATE master.trial_signups SET status = 'expired', otp_hash = NULL WHERE id = ? AND status = 'otp_sent'", id);
    }

    record Login(UUID id, String status, String claimHash, String codeHash, Instant expiresAt, Instant usedAt, int attempts, int issues) {
    }

    Optional<Login> findLogin(UUID id) {
        return jdbc.query("SELECT id, status, claim_hash, login_code_hash, login_code_expires_at, login_code_used_at, login_attempts, login_code_issues " +
                        "FROM master.trial_signups WHERE id = ? FOR UPDATE",
                (rs, i) -> new Login(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant(), rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toInstant(),
                        rs.getInt(7), rs.getInt(8)), id).stream().findFirst();
    }

    void setLoginCode(UUID id, String codeHash, Instant expiresAt) {
        jdbc.update("UPDATE master.trial_signups SET login_code_hash = ?, login_code_expires_at = ?, login_attempts = 0, login_code_issues = login_code_issues + 1 WHERE id = ?",
                codeHash, Timestamp.from(expiresAt), id);
    }

    void failedLogin(UUID id) {
        jdbc.update("UPDATE master.trial_signups SET login_attempts = login_attempts + 1 WHERE id = ?", id);
    }

    void consumeLoginCode(UUID id, Instant now) {
        jdbc.update("UPDATE master.trial_signups SET login_code_hash = NULL, login_code_used_at = ? WHERE id = ?", Timestamp.from(now), id);
    }

    /** The clinic and owner the sign-up's provisioning job created; empty until create_tenant has run. */
    record Refs(UUID tenantId, UUID ownerId) {
    }

    Optional<Refs> refs(UUID signupId) {
        return jdbc.query("SELECT created_tenant_id, created_owner_id FROM master.provisioning_jobs WHERE trial_signup_id = ? AND created_tenant_id IS NOT NULL AND created_owner_id IS NOT NULL",
                (rs, i) -> new Refs(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2))), signupId).stream().findFirst();
    }

    /** The owner's mobile hash for a clinic that is a trialing sandbox whose subscription is not converted (trial_ends_at is cleared on conversion; m7: not keyed on data_gate, which ADM-009 may flip before payment); empty for every other clinic. */
    Optional<String> sandboxOwnerMobileHash(UUID tenantId) {
        return jdbc.query("SELECT s.mobile_hash FROM tenants t JOIN master.provisioning_jobs j ON j.created_tenant_id = t.id JOIN master.trial_signups s ON s.id = j.trial_signup_id " +
                        "JOIN master.subscriptions sub ON sub.tenant_id = t.id WHERE t.id = ? AND t.status = 'trialing' AND sub.trial_ends_at IS NOT NULL",
                (rs, i) -> rs.getString(1), tenantId).stream().findFirst();
    }
}

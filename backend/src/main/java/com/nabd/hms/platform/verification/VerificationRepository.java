package com.nabd.hms.platform.verification;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PLG-LIVE: master.tenant_verifications and its submissions (platform-owned, no tenant RLS: every query names the tenant). */
@Repository
class VerificationRepository {

    record Row(UUID id, UUID tenantId, String tenantName, String kind, UUID subjectStaffId, String number, String state, String status, String rejectReason,
               Instant verifiedAt, Instant createdAt) {
    }

    static final UUID NO_STAFF = new UUID(0, 0);
    private static final String SELECT = "SELECT v.id, v.tenant_id, t.name, v.kind, v.subject_staff_id, v.number, v.state, v.status, v.reject_reason, v.verified_at, v.created_at " +
            "FROM master.tenant_verifications v JOIN tenants t ON t.id = v.tenant_id ";

    private final JdbcTemplate jdbc;

    VerificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Row row(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class), rs.getString("name"), rs.getString("kind"),
                rs.getObject("subject_staff_id", UUID.class), rs.getString("number"), rs.getString("state"), rs.getString("status"), rs.getString("reject_reason"),
                rs.getTimestamp("verified_at") == null ? null : rs.getTimestamp("verified_at").toInstant(), rs.getTimestamp("created_at").toInstant());
    }

    /** Region switch and whether the clinic came through self-serve sign-up (an operator-onboarded clinic was verified by the operator who made it). */
    boolean gateApplies(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT r.operator_verification_required AND EXISTS (SELECT 1 FROM master.provisioning_jobs j WHERE j.created_tenant_id = t.id AND j.origin = 'self_serve')
                FROM tenants t JOIN regions r ON r.code = t.region_code WHERE t.id = ?
                """, Boolean.class, tenantId));
    }

    boolean regionAsksForVerification(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT r.operator_verification_required FROM tenants t JOIN regions r ON r.code = t.region_code WHERE t.id = ?", Boolean.class, tenantId));
    }

    boolean anyVerified(UUID tenantId, List<String> kinds) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM master.tenant_verifications WHERE tenant_id = ? AND status = 'verified' AND kind = ANY (?::text[]))",
                Boolean.class, tenantId, kinds.toArray(new String[0])));
    }

    /** Creates or refreshes the registration. The same number and state that are already verified stay verified; any other change goes back to format_valid. */
    UUID upsert(UUID tenantId, String kind, UUID subject, String number, String state, UUID submittedBy) {
        return jdbc.queryForObject("""
                INSERT INTO master.tenant_verifications AS v (tenant_id, kind, subject_staff_id, number, state, submitted_by) VALUES (?,?,?,?,?,?)
                ON CONFLICT (tenant_id, kind, subject_staff_id) DO UPDATE SET
                  status = CASE WHEN v.status = 'verified' AND v.number = EXCLUDED.number AND v.state IS NOT DISTINCT FROM EXCLUDED.state THEN 'verified' ELSE 'format_valid' END,
                  verified_by = CASE WHEN v.status = 'verified' AND v.number = EXCLUDED.number AND v.state IS NOT DISTINCT FROM EXCLUDED.state THEN v.verified_by END,
                  verified_at = CASE WHEN v.status = 'verified' AND v.number = EXCLUDED.number AND v.state IS NOT DISTINCT FROM EXCLUDED.state THEN v.verified_at END,
                  reject_reason = NULL, number = EXCLUDED.number, state = EXCLUDED.state, submitted_by = EXCLUDED.submitted_by, updated_at = now()
                RETURNING id
                """, UUID.class, tenantId, kind, subject, number, state, submittedBy);
    }

    /** false when this step-up confirmation was already used. */
    boolean consume(UUID stepUpId, UUID verificationId, UUID tenantId, UUID staffId) {
        try {
            return jdbc.update("INSERT INTO master.tenant_verification_submissions (step_up_id, verification_id, tenant_id, submitted_by) VALUES (?,?,?,?)",
                    stepUpId, verificationId, tenantId, staffId) == 1;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    List<Row> forTenant(UUID tenantId) {
        return jdbc.query(SELECT + "WHERE v.tenant_id = ? ORDER BY v.created_at", VerificationRepository::row, tenantId);
    }

    List<Row> queue(String status) {
        return jdbc.query(SELECT + "WHERE v.status = ? ORDER BY v.created_at LIMIT 500", VerificationRepository::row, status);
    }

    Optional<Row> find(UUID id) {
        return jdbc.query(SELECT + "WHERE v.id = ?", VerificationRepository::row, id).stream().findFirst();
    }

    /** IN4-O11: only a verified row moves; it becomes rejected with the operator's reason, so the clinic sees why and can resubmit. */
    boolean revoke(UUID id, String reason) {
        return jdbc.update("UPDATE master.tenant_verifications SET status = 'rejected', verified_by = NULL, verified_at = NULL, reject_reason = ?, updated_at = now() " +
                "WHERE id = ? AND status = 'verified'", reason, id) == 1;
    }

    /** Only a format_valid row moves; a row already decided (or changed by a resubmission meanwhile) is a 0. */
    boolean decide(UUID id, String to, UUID operatorId, String reason) {
        return jdbc.update("UPDATE master.tenant_verifications SET status = ?, verified_by = ?, verified_at = CASE WHEN ? = 'verified' THEN now() END, reject_reason = ?, updated_at = now() " +
                "WHERE id = ? AND status = 'format_valid'", to, "verified".equals(to) ? operatorId : null, to, reason, id) == 1;
    }
}

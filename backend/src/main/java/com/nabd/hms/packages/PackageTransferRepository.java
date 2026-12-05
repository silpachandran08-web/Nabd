package com.nabd.hms.packages;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** FIN-029: package_transfers. Every query names the tenant; RLS is the second wall. */
@Repository
class PackageTransferRepository {

    record Transfer(UUID id, UUID instanceId, UUID fromPatientId, UUID toPatientId, String status, String otpRef,
                    Instant otpExpiresAt, int otpAttempts) {
    }

    private final JdbcTemplate jdbc;

    PackageTransferRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** An earlier code for the same instance stops working the moment a new one is asked for. */
    void cancelPending(UUID tenantId, UUID instanceId) {
        jdbc.update("UPDATE package_transfers SET status = 'cancelled', otp_ref = NULL WHERE tenant_id = ? AND instance_id = ? AND status = 'pending_otp'",
                tenantId, instanceId);
    }

    void insert(UUID id, UUID tenantId, UUID instanceId, UUID from, UUID to, String otpRef, Instant expiresAt, UUID requestedBy) {
        jdbc.update("INSERT INTO package_transfers (id, tenant_id, instance_id, from_patient_id, to_patient_id, otp_ref, otp_expires_at, requested_by) " +
                "VALUES (?,?,?,?,?,?,?,?)", id, tenantId, instanceId, from, to, otpRef, java.sql.Timestamp.from(expiresAt), requestedBy);
    }

    Optional<Transfer> find(UUID tenantId, UUID id) {
        return jdbc.query("SELECT id, instance_id, from_patient_id, to_patient_id, status, otp_ref, otp_expires_at, otp_attempts " +
                        "FROM package_transfers WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Transfer(rs.getObject("id", UUID.class), rs.getObject("instance_id", UUID.class),
                        rs.getObject("from_patient_id", UUID.class), rs.getObject("to_patient_id", UUID.class), rs.getString("status"),
                        rs.getString("otp_ref"), rs.getTimestamp("otp_expires_at").toInstant(), rs.getInt("otp_attempts")),
                tenantId, id).stream().findFirst();
    }

    int addAttempt(UUID tenantId, UUID id) {
        return jdbc.queryForObject("UPDATE package_transfers SET otp_attempts = otp_attempts + 1 WHERE tenant_id = ? AND id = ? RETURNING otp_attempts",
                Integer.class, tenantId, id);
    }

    void expire(UUID tenantId, UUID id) {
        jdbc.update("UPDATE package_transfers SET status = 'expired', otp_ref = NULL WHERE tenant_id = ? AND id = ? AND status = 'pending_otp'", tenantId, id);
    }

    /** Single use: only a still-pending row completes, and the stored hash goes with it. */
    boolean complete(UUID tenantId, UUID id) {
        return jdbc.update("UPDATE package_transfers SET status = 'completed', otp_ref = NULL, completed_at = now() " +
                "WHERE tenant_id = ? AND id = ? AND status = 'pending_otp'", tenantId, id) == 1;
    }
}

package com.nabd.hms.pharmacy;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PHL-017: dispense_verifications (one per Verify press, consumed by one dispense) and dispense_verification_decisions. */
@Repository
class PharmacyVerificationRepository {

    record Header(UUID id, UUID verifiedBy, Instant verifiedAt) {
    }

    record Decision(UUID lineRef, UUID itemId, String alertCode, String decision) {
    }

    private final JdbcTemplate jdbc;

    PharmacyVerificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Header insert(UUID t, UUID entryId, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO dispense_verifications (tenant_id, worklist_entry_id, verified_by) VALUES (?, ?, ?) RETURNING id, verified_by, verified_at",
                (rs, i) -> new Header(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getTimestamp(3).toInstant()), t, entryId, staffId);
    }

    void insertDecision(UUID t, UUID verificationId, UUID entryId, UUID lineRef, UUID itemId, String alertCode, String decision, String reason, UUID by) {
        jdbc.update("INSERT INTO dispense_verification_decisions (tenant_id, verification_id, worklist_entry_id, line_ref, item_id, alert_code, decision, reason, decided_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", t, verificationId, entryId, lineRef, itemId, alertCode, decision, reason, by);
    }

    /** The newest verification of the entry that no dispense has used yet. */
    Optional<Header> latestOpen(UUID t, UUID entryId) {
        return jdbc.query("SELECT id, verified_by, verified_at FROM dispense_verifications WHERE tenant_id = ? AND worklist_entry_id = ? AND consumed_dispense_id IS NULL " +
                "ORDER BY verified_at DESC, id DESC LIMIT 1",
                (rs, i) -> new Header(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getTimestamp(3).toInstant()), t, entryId).stream().findFirst();
    }

    List<Decision> decisions(UUID t, UUID verificationId) {
        return jdbc.query("SELECT line_ref, item_id, alert_code, decision FROM dispense_verification_decisions WHERE tenant_id = ? AND verification_id = ?",
                (rs, i) -> new Decision(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4)), t, verificationId);
    }

    /** Single use: true only for the one dispense that gets here first. */
    boolean consume(UUID t, UUID verificationId, UUID dispenseId) {
        return jdbc.update("UPDATE dispense_verifications SET consumed_dispense_id = ?, consumed_at = now() WHERE tenant_id = ? AND id = ? AND consumed_dispense_id IS NULL",
                dispenseId, t, verificationId) == 1;
    }

    /** Refusals on entries of this prescriber, newest first. */
    List<com.nabd.hms.pharmacy.dto.VerificationDtos.Refusal> refusalsFor(UUID t, UUID doctorId, int limit) {
        return jdbc.query("SELECT d.worklist_entry_id, w.prescription_id, d.line_ref, d.alert_code, d.reason, d.decided_by, d.decided_at " +
                "FROM dispense_verification_decisions d JOIN pharmacy_worklist_entries w ON w.id = d.worklist_entry_id AND w.tenant_id = d.tenant_id " +
                "WHERE d.tenant_id = ? AND d.decision = 'refuse' AND w.doctor_id = ? ORDER BY d.decided_at DESC, d.id DESC LIMIT ?",
                (rs, i) -> new com.nabd.hms.pharmacy.dto.VerificationDtos.Refusal(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getString(4), rs.getString(5), rs.getObject(6, UUID.class), rs.getTimestamp(7).toInstant()), t, doctorId, limit);
    }
}

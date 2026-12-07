package com.nabd.hms.insurance.internal;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** FIN-038: SQL of the claims tables (claims, claim_lines, claim_settlements, claim_deductions, claim_events). Every row is the bound tenant's. */
@Repository
class ClaimRepository {

    record ClaimRow(UUID id, UUID invoiceId, UUID patientId, UUID preauthId, UUID payerId, String payerName, String market, String externalRef, String status,
                    long claimedMinor, Long approvedMinor, long paidMinor, long deductedMinor, String currency, Instant submittedAt, Instant settledAt,
                    String failureReason, Instant createdAt) {
    }

    record LineRow(UUID id, UUID invoiceLineId, String codeSystem, String code, long claimedMinor, Long approvedMinor, String denialCode) {
    }

    record DeductionRow(UUID id, long amountMinor, String reasonCode, String reason, String decision, Instant createdAt) {
    }

    record EventRow(UUID id, String kind, String fromStatus, String toStatus, String message, Instant createdAt) {
    }

    /** One open claim for the receivables report: outstanding is claimed - paid - deductions already decided. */
    record OpenRow(UUID payerId, String payerName, String currency, long outstandingMinor, Instant submittedAt) {
    }

    private static final String SELECT = "SELECT c.id, c.invoice_id, c.patient_id, c.preauth_id, c.payer_id, p.name AS payer_name, c.market, c.external_ref, c.status, " +
            "c.claimed_minor, c.approved_minor, c.paid_minor, c.deducted_minor, c.currency, c.submitted_at, c.settled_at, c.failure_reason, c.created_at " +
            "FROM claims c JOIN insurance_payers p ON p.id = c.payer_id ";

    private static ClaimRow claim(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new ClaimRow(rs.getObject("id", UUID.class), rs.getObject("invoice_id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getObject("preauth_id", UUID.class),
                rs.getObject("payer_id", UUID.class), rs.getString("payer_name"), rs.getString("market"), rs.getString("external_ref"), rs.getString("status"),
                rs.getLong("claimed_minor"), (Long) rs.getObject("approved_minor"), rs.getLong("paid_minor"), rs.getLong("deducted_minor"),
                rs.getString("currency"), instant(rs.getTimestamp("submitted_at")), instant(rs.getTimestamp("settled_at")), rs.getString("failure_reason"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private final JdbcTemplate jdbc;

    ClaimRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** lock = FOR UPDATE: two remittances for one claim run one after the other. */
    Optional<ClaimRow> find(UUID tenantId, UUID id, boolean lock) {
        return jdbc.query(SELECT + "WHERE c.tenant_id = ? AND c.id = ?" + (lock ? " FOR UPDATE OF c" : ""), ClaimRepository::claim, tenantId, id).stream().findFirst();
    }

    Optional<ClaimRow> findByInvoicePayer(UUID tenantId, UUID invoiceId, UUID payerId) {
        return jdbc.query(SELECT + "WHERE c.tenant_id = ? AND c.invoice_id = ? AND c.payer_id = ? FOR UPDATE OF c", ClaimRepository::claim, tenantId, invoiceId, payerId)
                .stream().findFirst();
    }

    UUID insert(UUID tenantId, UUID invoiceId, UUID patientId, UUID preauthId, UUID payerId, String market, long claimedMinor, String currency, List<UUID> documentIds, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO claims (tenant_id, invoice_id, patient_id, preauth_id, payer_id, market, claimed_minor, currency, document_ids, created_by) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?) RETURNING id", UUID.class, tenantId, invoiceId, patientId, preauthId, payerId, market, claimedMinor, currency,
                documentIds.toArray(UUID[]::new), staffId);
    }

    void replaceLines(UUID tenantId, UUID claimId, List<LineRow> lines) {
        jdbc.update("DELETE FROM claim_lines WHERE tenant_id = ? AND claim_id = ?", tenantId, claimId);
        for (LineRow l : lines) {
            jdbc.update("INSERT INTO claim_lines (tenant_id, claim_id, invoice_line_id, code_system, code, claimed_minor) VALUES (?,?,?,?,?,?)",
                    tenantId, claimId, l.invoiceLineId(), l.codeSystem(), l.code(), l.claimedMinor());
        }
    }

    List<LineRow> lines(UUID tenantId, UUID claimId) {
        return jdbc.query("SELECT id, invoice_line_id, code_system, code, claimed_minor, approved_minor, denial_code FROM claim_lines WHERE tenant_id = ? AND claim_id = ? ORDER BY id",
                (rs, i) -> new LineRow(rs.getObject("id", UUID.class), rs.getObject("invoice_line_id", UUID.class), rs.getString("code_system"), rs.getString("code"),
                        rs.getLong("claimed_minor"), (Long) rs.getObject("approved_minor"), rs.getString("denial_code")), tenantId, claimId);
    }

    /** A first or repeated submission: scrub_failed keeps its reason, a sent claim gets its partner reference. */
    void setSubmission(UUID tenantId, UUID id, String status, String externalRef, String failureReason, Instant submittedAt, String currentStatus) {
        jdbc.update("UPDATE claims SET status = ?, external_ref = COALESCE(?, external_ref), failure_reason = ?, submitted_at = COALESCE(?, submitted_at), updated_at = now() " +
                "WHERE tenant_id = ? AND id = ? AND status = ?", status, externalRef, failureReason, submittedAt == null ? null : Timestamp.from(submittedAt),
                tenantId, id, currentStatus);
    }

    void setStatus(UUID tenantId, UUID id, String status) {
        jdbc.update("UPDATE claims SET status = ?, updated_at = now() WHERE tenant_id = ? AND id = ?", status, tenantId, id);
    }

    /** The settlement row is the idempotency record: empty = this (claim, ref) was already recorded. */
    Optional<UUID> insertSettlement(UUID tenantId, UUID claimId, String ref, String kind, long paidMinor, long deductionMinor, UUID staffId) {
        return jdbc.query("INSERT INTO claim_settlements (tenant_id, claim_id, settlement_ref, kind, paid_minor, deduction_minor, recorded_by) VALUES (?,?,?,?,?,?,?) " +
                        "ON CONFLICT (tenant_id, claim_id, settlement_ref) DO NOTHING RETURNING id", (rs, i) -> rs.getObject("id", UUID.class),
                tenantId, claimId, ref, kind, paidMinor, deductionMinor, staffId).stream().findFirst();
    }

    /** [paid, deduction, kind] of an earlier remittance with this reference. */
    Optional<Object[]> settlementByRef(UUID tenantId, UUID claimId, String ref) {
        return jdbc.query("SELECT kind, paid_minor, deduction_minor FROM claim_settlements WHERE tenant_id = ? AND claim_id = ? AND settlement_ref = ?",
                (rs, i) -> new Object[]{rs.getString("kind"), rs.getLong("paid_minor"), rs.getLong("deduction_minor")}, tenantId, claimId, ref).stream().findFirst();
    }

    void insertDeduction(UUID tenantId, UUID claimId, UUID settlementId, long amountMinor, String reasonCode, String reason) {
        jdbc.update("INSERT INTO claim_deductions (tenant_id, claim_id, settlement_id, amount_minor, reason_code, reason) VALUES (?,?,?,?,?,?)",
                tenantId, claimId, settlementId, amountMinor, reasonCode, reason);
    }

    void addTotals(UUID tenantId, UUID id, long paidMinor, long deductedMinor, String status, boolean settled) {
        jdbc.update("UPDATE claims SET paid_minor = paid_minor + ?, deducted_minor = deducted_minor + ?, status = ?, " +
                        "settled_at = CASE WHEN ? THEN now() ELSE settled_at END, updated_at = now() WHERE tenant_id = ? AND id = ?",
                paidMinor, deductedMinor, status, settled, tenantId, id);
    }

    void setApproved(UUID tenantId, UUID id, long approvedMinor) {
        jdbc.update("UPDATE claims SET approved_minor = ?, updated_at = now() WHERE tenant_id = ? AND id = ?", approvedMinor, tenantId, id);
    }

    List<DeductionRow> deductions(UUID tenantId, UUID claimId) {
        return jdbc.query("SELECT id, amount_minor, reason_code, reason, decision, created_at FROM claim_deductions WHERE tenant_id = ? AND claim_id = ? ORDER BY created_at, id",
                (rs, i) -> new DeductionRow(rs.getObject("id", UUID.class), rs.getLong("amount_minor"), rs.getString("reason_code"), rs.getString("reason"),
                        rs.getString("decision"), rs.getTimestamp("created_at").toInstant()), tenantId, claimId);
    }

    /** False when the (claim, ref) event was already recorded (a redelivered partner event). */
    boolean insertEvent(UUID tenantId, UUID claimId, String kind, String from, String to, String message, String eventRef, UUID actorId) {
        return jdbc.update("INSERT INTO claim_events (tenant_id, claim_id, kind, from_status, to_status, message, event_ref, actor_id) VALUES (?,?,?,?,?,?,?,?) " +
                "ON CONFLICT DO NOTHING", tenantId, claimId, kind, from, to, message, eventRef, actorId) > 0;
    }

    List<EventRow> events(UUID tenantId, UUID claimId) {
        return jdbc.query("SELECT id, kind, from_status, to_status, message, created_at FROM claim_events WHERE tenant_id = ? AND claim_id = ? ORDER BY created_at, id",
                (rs, i) -> new EventRow(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("from_status"), rs.getString("to_status"),
                        rs.getString("message"), rs.getTimestamp("created_at").toInstant()), tenantId, claimId);
    }

    /** Newest first; cursor = "<created_at micros>_<id>" of the last row of the previous page. limit + 1 rows are read to know whether there is a next page. */
    List<ClaimRow> list(UUID tenantId, String status, UUID payerId, Instant beforeCreated, UUID beforeId, int limit) {
        StringBuilder sql = new StringBuilder(SELECT + "WHERE c.tenant_id = ?");
        List<Object> args = new ArrayList<>(List.of(tenantId));
        if (status != null) {
            sql.append(" AND c.status = ?");
            args.add(status);
        }
        if (payerId != null) {
            sql.append(" AND c.payer_id = ?");
            args.add(payerId);
        }
        if (beforeCreated != null) {
            sql.append(" AND (c.created_at, c.id) < (?, ?)");
            args.add(Timestamp.from(beforeCreated));
            args.add(beforeId);
        }
        sql.append(" ORDER BY c.created_at DESC, c.id DESC LIMIT ?");
        args.add(limit + 1);
        return jdbc.query(sql.toString(), ClaimRepository::claim, args.toArray());
    }

    /** Claims that were sent and still have something owed, submitted on or before {@code until}. */
    List<OpenRow> open(UUID tenantId, Instant until) {
        return jdbc.query("SELECT c.payer_id, p.name AS payer_name, c.currency, c.submitted_at, c.claimed_minor - c.paid_minor - COALESCE((SELECT SUM(d.amount_minor) " +
                        "FROM claim_deductions d WHERE d.tenant_id = c.tenant_id AND d.claim_id = c.id AND d.decision IN ('bill_patient', 'write_off')), 0) AS outstanding " +
                        "FROM claims c JOIN insurance_payers p ON p.id = c.payer_id WHERE c.tenant_id = ? AND c.submitted_at IS NOT NULL AND c.submitted_at < ? " +
                        "AND c.status NOT IN ('draft', 'scrub_failed', 'written_off') ORDER BY lower(p.name), c.payer_id, c.submitted_at",
                (rs, i) -> new OpenRow(rs.getObject("payer_id", UUID.class), rs.getString("payer_name"), rs.getString("currency"), rs.getLong("outstanding"),
                        rs.getTimestamp("submitted_at").toInstant()), tenantId, Timestamp.from(until)).stream().filter(r -> r.outstandingMinor() > 0).toList();
    }
}

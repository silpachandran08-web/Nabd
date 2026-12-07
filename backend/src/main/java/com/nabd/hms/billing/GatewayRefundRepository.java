package com.nabd.hms.billing;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** FIN-021: gateway_refunds and patient_advances. Every method runs inside the tenant transaction (RLS). */
@Repository
class GatewayRefundRepository {

    record Refund(UUID id, UUID paymentId, UUID advanceId, UUID refundRequestId, String provider, String providerRefundId, long amountMinor,
                  String currency, String status, String failureReason, UUID requestedBy, Instant createdAt, Instant completedAt) {
    }

    record Source(UUID paymentId, UUID invoiceId, String method, String gateway, String gatewayRef, long amountMinor, String currency) {
    }

    record Advance(UUID id, UUID patientId, UUID appointmentId, String provider, String gatewayRef, long amountMinor, String currency,
                   long appliedMinor, String status, String source) {
        long heldMinor() {
            return amountMinor - appliedMinor;
        }
    }

    private static final String REFUND_COLS = "id, payment_id, advance_id, refund_request_id, provider, provider_refund_id, amount_minor, " +
            "currency, status, failure_reason, requested_by, created_at, completed_at";
    private static final RowMapper<Refund> REFUND = (rs, i) -> new Refund(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class),
            rs.getObject("advance_id", UUID.class), rs.getObject("refund_request_id", UUID.class), rs.getString("provider"),
            rs.getString("provider_refund_id"), rs.getLong("amount_minor"), rs.getString("currency"), rs.getString("status"),
            rs.getString("failure_reason"), rs.getObject("requested_by", UUID.class), rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("completed_at") == null ? null : rs.getTimestamp("completed_at").toInstant());

    private static final String ADVANCE_COLS = "id, patient_id, appointment_id, provider, gateway_ref, amount_minor, currency, applied_minor, status, source";
    private static final RowMapper<Advance> ADVANCE = (rs, i) -> new Advance(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class),
            rs.getObject("appointment_id", UUID.class), rs.getString("provider"), rs.getString("gateway_ref"), rs.getLong("amount_minor"),
            rs.getString("currency"), rs.getLong("applied_minor"), rs.getString("status"), rs.getString("source"));

    private final JdbcTemplate jdbc;

    GatewayRefundRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- gateway_refunds ----------------------------------------------------------------------------------------------------

    /** The invoice payment a refund goes back to, with its gateway columns (gateway null = recorded by hand). */
    Optional<Source> source(UUID tenantId, UUID paymentId) {
        return jdbc.query("SELECT p.id, p.invoice_id, p.method, p.gateway, p.gateway_ref, p.amount_minor, i.currency FROM invoice_payments p " +
                        "JOIN invoices i ON i.id = p.invoice_id WHERE p.tenant_id = ? AND p.id = ? AND p.kind = 'payment'",
                (rs, i) -> new Source(rs.getObject("id", UUID.class), rs.getObject("invoice_id", UUID.class), rs.getString("method"),
                        rs.getString("gateway"), rs.getString("gateway_ref"), rs.getLong("amount_minor"), rs.getString("currency")),
                tenantId, paymentId).stream().findFirst();
    }

    /** What this request already sent back from this payment: live gateway refunds plus recorded (cash or gateway) negatives. */
    long committedMinor(UUID tenantId, UUID requestId, UUID paymentId) {
        return jdbc.queryForObject("SELECT COALESCE((SELECT SUM(amount_minor) FROM gateway_refunds WHERE tenant_id = ? AND refund_request_id = ? " +
                        "AND payment_id = ? AND status = 'processing'), 0) + COALESCE((SELECT SUM(-amount_minor) FROM invoice_payments " +
                        "WHERE tenant_id = ? AND refund_request_id = ? AND refund_of_payment_id = ?), 0)",
                Long.class, tenantId, requestId, paymentId, tenantId, requestId, paymentId);
    }

    UUID insertPaymentRefund(UUID tenantId, UUID paymentId, UUID requestId, String provider, long amountMinor, String currency, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO gateway_refunds (tenant_id, payment_id, refund_request_id, provider, amount_minor, currency, requested_by) " +
                "VALUES (?,?,?,?,?,?,?) RETURNING id", UUID.class, tenantId, paymentId, requestId, provider, amountMinor, currency, staffId);
    }

    /** @return empty when this deposit already has a live (processing or processed) refund: a repeated cancel event. */
    Optional<UUID> insertAdvanceRefund(UUID tenantId, UUID advanceId, String provider, long amountMinor, String currency) {
        return jdbc.query("INSERT INTO gateway_refunds (tenant_id, advance_id, provider, amount_minor, currency) VALUES (?,?,?,?,?) " +
                        "ON CONFLICT (tenant_id, advance_id) WHERE advance_id IS NOT NULL AND status <> 'failed' DO NOTHING RETURNING id",
                (rs, i) -> rs.getObject("id", UUID.class), tenantId, advanceId, provider, amountMinor, currency).stream().findFirst();
    }

    void accepted(UUID id, String providerRefundId) {
        jdbc.update("UPDATE gateway_refunds SET provider_refund_id = ? WHERE id = ? AND status = 'processing'", providerRefundId, id);
    }

    /** processing -> processed / failed only; 0 when it already moved (a repeated webhook). */
    int complete(UUID id, String status, String reason, Instant at) {
        return jdbc.update("UPDATE gateway_refunds SET status = ?, failure_reason = ?, completed_at = ? WHERE id = ? AND status = 'processing'",
                status, reason, Timestamp.from(at), id);
    }

    Optional<Refund> lockByProviderId(String provider, String providerRefundId) {
        return jdbc.query("SELECT " + REFUND_COLS + " FROM gateway_refunds WHERE provider = ? AND provider_refund_id = ? FOR UPDATE",
                REFUND, provider, providerRefundId).stream().findFirst();
    }

    Optional<Refund> find(UUID id) {
        return jdbc.query("SELECT " + REFUND_COLS + " FROM gateway_refunds WHERE id = ?", REFUND, id).stream().findFirst();
    }

    List<Refund> forRequest(UUID tenantId, UUID requestId) {
        return jdbc.query("SELECT " + REFUND_COLS + " FROM gateway_refunds WHERE tenant_id = ? AND refund_request_id = ? ORDER BY created_at, id",
                REFUND, tenantId, requestId);
    }

    // ---- patient_advances ---------------------------------------------------------------------------------------------------

    /** A paid deposit becomes a held advance; empty when this intent was turned into one before (a repeated webhook). */
    Optional<UUID> insertDeposit(UUID tenantId, UUID patientId, UUID appointmentId, UUID intentId, String provider, String gatewayRef,
                                 long amountMinor, String currency) {
        return jdbc.query("INSERT INTO patient_advances (tenant_id, patient_id, source, appointment_id, payment_intent_id, provider, gateway_ref, " +
                        "amount_minor, currency) VALUES (?,?,'deposit',?,?,?,?,?,?) ON CONFLICT (tenant_id, payment_intent_id) DO NOTHING RETURNING id",
                (rs, i) -> rs.getObject("id", UUID.class), tenantId, patientId, appointmentId, intentId, provider, gatewayRef, amountMinor, currency)
                .stream().findFirst();
    }

    /** COM-059: a referral reward as a held credit (no payment, no gateway); empty when this attribution was already issued (a repeated sweep). */
    Optional<UUID> insertReferralCredit(UUID tenantId, UUID patientId, UUID attributionId, long amountMinor, String currency, java.time.Instant expiresAt) {
        return jdbc.query("INSERT INTO patient_advances (tenant_id, patient_id, source, source_ref, amount_minor, currency, expires_at) VALUES (?,?,'referral_reward',?,?,?,?) " +
                        "ON CONFLICT (tenant_id, source_ref) WHERE source_ref IS NOT NULL DO NOTHING RETURNING id",
                (rs, i) -> rs.getObject("id", UUID.class), tenantId, patientId, attributionId, amountMinor, currency, java.sql.Timestamp.from(expiresAt)).stream().findFirst();
    }

    /** COM-059: the credit already issued for this attribution, when a sweep died between issuing and telling engagement. */
    Optional<UUID> referralCreditOf(UUID tenantId, UUID attributionId) {
        return jdbc.query("SELECT id FROM patient_advances WHERE tenant_id = ? AND source_ref = ?", (rs, i) -> rs.getObject(1, UUID.class), tenantId, attributionId).stream().findFirst();
    }

    /** Held advances that can be applied: locked, then any with a refund in flight dropped (FIN-021-D1). */
    List<Advance> lockHeld(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT " + ADVANCE_COLS + " FROM patient_advances WHERE tenant_id = ? AND patient_id = ? AND status = 'held' " +
                "AND (expires_at IS NULL OR expires_at > now()) ORDER BY created_at, id FOR UPDATE", ADVANCE, tenantId, patientId).stream().filter(a -> !refundInFlight(a.id())).toList();
    }

    /** Call after locking the advance: a separate statement takes a fresh snapshot, so it sees a refund committed while we waited on the lock. */
    boolean refundInFlight(UUID advanceId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM gateway_refunds WHERE advance_id = ? AND status = 'processing')",
                Boolean.class, advanceId));
    }

    /** FIN-021-D2: a reschedule gives the visit a new appointment id; the deposit and its payment link follow it. */
    int moveDeposits(UUID tenantId, UUID fromAppointmentId, UUID toAppointmentId, Instant at) {
        return jdbc.update("UPDATE patient_advances SET appointment_id = ?, updated_at = ? WHERE tenant_id = ? AND appointment_id = ? AND source = 'deposit'",
                toAppointmentId, Timestamp.from(at), tenantId, fromAppointmentId);
    }

    int moveDepositIntents(UUID tenantId, UUID fromAppointmentId, UUID toAppointmentId) {
        return jdbc.update("UPDATE payment_intents SET purpose_ref = ? WHERE tenant_id = ? AND purpose = 'deposit' AND purpose_ref = ?",
                toAppointmentId, tenantId, fromAppointmentId);
    }

    /** FIN-021-D5: a refund whose gateway answer we never stored, found by our own id echoed back as the receipt. */
    Optional<Refund> lockUnconfirmed(UUID id, String provider) {
        return jdbc.query("SELECT " + REFUND_COLS + " FROM gateway_refunds WHERE id = ? AND provider = ? AND provider_refund_id IS NULL FOR UPDATE",
                REFUND, id, provider).stream().findFirst();
    }

    Optional<Advance> lockDeposit(UUID tenantId, UUID appointmentId) {
        return jdbc.query("SELECT " + ADVANCE_COLS + " FROM patient_advances WHERE tenant_id = ? AND appointment_id = ? AND source = 'deposit' " +
                "ORDER BY created_at DESC LIMIT 1 FOR UPDATE", ADVANCE, tenantId, appointmentId).stream().findFirst();
    }

    Optional<Advance> lockAdvance(UUID id) {
        return jdbc.query("SELECT " + ADVANCE_COLS + " FROM patient_advances WHERE id = ? FOR UPDATE", ADVANCE, id).stream().findFirst();
    }

    void applied(UUID id, long appliedMinor, String status, Instant at) {
        jdbc.update("UPDATE patient_advances SET applied_minor = ?, status = ?, updated_at = ? WHERE id = ?", appliedMinor, status, Timestamp.from(at), id);
    }

    int moveAdvance(UUID id, String from, String to, UUID forfeitInvoiceId, Instant at) {
        return jdbc.update("UPDATE patient_advances SET status = ?, forfeit_invoice_id = COALESCE(?, forfeit_invoice_id), updated_at = ? " +
                "WHERE id = ? AND status = ?", to, forfeitInvoiceId, Timestamp.from(at), id, from);
    }

    /** Stamps the gateway columns on a payment the atomic path just wrote under {@code key} (an applied or forfeited deposit). */
    UUID tagPayment(UUID tenantId, String key, String gateway, String gatewayRef) {
        return jdbc.queryForObject("UPDATE invoice_payments SET gateway = ?, gateway_ref = ? WHERE tenant_id = ? AND idempotency_key = ? RETURNING id",
                UUID.class, gateway, gatewayRef, tenantId, key);
    }

    boolean hasInvoice(UUID tenantId, UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM invoices WHERE tenant_id = ? AND patient_id = ?)",
                Boolean.class, tenantId, patientId));
    }

    Optional<UUID> depositIntent(UUID tenantId, UUID appointmentId) {
        return jdbc.query("SELECT id FROM payment_intents WHERE tenant_id = ? AND purpose = 'deposit' AND purpose_ref = ? " +
                        "AND status IN ('created', 'paid') ORDER BY created_at DESC LIMIT 1",
                (rs, i) -> rs.getObject("id", UUID.class), tenantId, appointmentId).stream().findFirst();
    }

    Optional<String> patientFirstName(UUID tenantId, UUID patientId) {
        return jdbc.queryForList("SELECT split_part(btrim(name), ' ', 1) FROM patients WHERE tenant_id = ? AND id = ?",
                String.class, tenantId, patientId).stream().filter(n -> n != null && !n.isBlank()).findFirst();
    }

    /** The clinic's first active owner: recorded_by for system-written rows (a forfeited deposit). */
    Optional<UUID> ownerStaff(UUID tenantId) {
        return jdbc.queryForList("SELECT s.id FROM staff s JOIN roles r ON r.id = s.role_id WHERE s.tenant_id = ? AND r.name = 'Owner' " +
                "AND s.status = 'active' ORDER BY s.id LIMIT 1", UUID.class, tenantId).stream().findFirst();
    }
}

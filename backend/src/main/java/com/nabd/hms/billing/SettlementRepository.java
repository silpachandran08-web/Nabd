package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.Fin022Settlements;
import com.nabd.hms.billing.gateway.PaymentGateway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** FIN-022: gateway_settlements and gateway_settlement_lines, plus the read-only lookups that match them to Nabd payments. Runs inside the tenant transaction (RLS). */
@Repository
class SettlementRepository {

    record OpenLine(UUID id, String gatewayRef, String kind, long amountMinor) {
    }

    record Found(UUID paymentId, long amountMinor, String currency) {
    }

    private static final String PAYMENT_MINOR = "COALESCE(p.amount_minor, (p.amount * 100)::bigint)";

    private final JdbcTemplate jdbc;

    SettlementRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Empty when this settlement id is already stored (the job is idempotent per settlement id). */
    Optional<UUID> insertSettlement(UUID tenantId, PaymentGateway.SettlementReport r) {
        return jdbc.query("INSERT INTO gateway_settlements (tenant_id, provider, provider_settlement_id, settled_on, gross_minor, fees_minor, tax_on_fees_minor, net_minor, currency) " +
                        "VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT ON CONSTRAINT gateway_settlements_unique DO NOTHING RETURNING id",
                (rs, i) -> rs.getObject("id", UUID.class), tenantId, r.provider(), r.settlementId(), r.settledOn(), r.grossMinor(), r.feesMinor(),
                r.taxOnFeesMinor(), r.netMinor(), r.currency()).stream().findFirst();
    }

    UUID settlementId(UUID tenantId, String provider, String providerSettlementId) {
        return jdbc.queryForObject("SELECT id FROM gateway_settlements WHERE tenant_id = ? AND provider = ? AND provider_settlement_id = ?", UUID.class,
                tenantId, provider, providerSettlementId);
    }

    void insertLine(UUID tenantId, UUID settlementId, PaymentGateway.SettlementLine l) {
        jdbc.update("INSERT INTO gateway_settlement_lines (tenant_id, settlement_id, gateway_ref, amount_minor, fee_minor, tax_minor, kind) VALUES (?,?,?,?,?,?,?) " +
                "ON CONFLICT ON CONSTRAINT gateway_settlement_lines_unique DO NOTHING", tenantId, settlementId, l.gatewayRef(), l.amountMinor(), l.feeMinor(), l.taxMinor(), l.kind());
    }

    /** Lines still waiting for a match: a payment recorded after the settlement arrived is picked up on the next run. */
    List<OpenLine> openLines(UUID tenantId, UUID settlementId) {
        return jdbc.query("SELECT id, gateway_ref, kind, amount_minor FROM gateway_settlement_lines WHERE tenant_id = ? AND settlement_id = ? AND match_status <> 'matched' ORDER BY id",
                (rs, i) -> new OpenLine(rs.getObject("id", UUID.class), rs.getString("gateway_ref"), rs.getString("kind"), rs.getLong("amount_minor")), tenantId, settlementId);
    }

    /** A captured payment: the desk's invoice payment first, then a paid intent that has no invoice payment (a booking deposit). */
    Optional<Found> findPayment(UUID tenantId, String provider, String gatewayRef) {
        Optional<Found> p = jdbc.query("SELECT p.id, " + PAYMENT_MINOR + " AS minor, COALESCE(p.currency, i.currency) AS currency FROM invoice_payments p JOIN invoices i ON i.id = p.invoice_id AND i.tenant_id = p.tenant_id " +
                        "WHERE p.tenant_id = ? AND p.gateway = ? AND p.gateway_ref = ? AND p.kind = 'payment' LIMIT 1",
                (rs, i) -> new Found(rs.getObject("id", UUID.class), rs.getLong("minor"), rs.getString("currency")), tenantId, provider, gatewayRef).stream().findFirst();
        if (p.isPresent()) return p;
        return jdbc.query("SELECT payment_id, amount_minor, currency FROM payment_intents WHERE tenant_id = ? AND provider = ? AND gateway_ref = ? AND status IN ('paid','refunded','partially_refunded') LIMIT 1",
                (rs, i) -> new Found(rs.getObject("payment_id", UUID.class), rs.getLong("amount_minor"), rs.getString("currency")), tenantId, provider, gatewayRef).stream().findFirst();
    }

    Optional<Found> findRefund(UUID tenantId, String provider, String providerRefundId) {
        return jdbc.query("SELECT payment_id, amount_minor, currency FROM gateway_refunds WHERE tenant_id = ? AND provider = ? AND provider_refund_id = ? AND status = 'processed' LIMIT 1",
                (rs, i) -> new Found(rs.getObject("payment_id", UUID.class), rs.getLong("amount_minor"), rs.getString("currency")), tenantId, provider, providerRefundId).stream().findFirst();
    }

    void setMatch(UUID tenantId, UUID lineId, String status, UUID paymentId, Long nabdAmountMinor) {
        jdbc.update("UPDATE gateway_settlement_lines SET match_status = ?, payment_id = ?, nabd_amount_minor = ?, matched_at = CASE WHEN ? = 'matched' THEN now() ELSE NULL END " +
                "WHERE tenant_id = ? AND id = ?", status, paymentId, nabdAmountMinor, status, tenantId, lineId);
    }

    // ---- reads -------------------------------------------------------------------------------------------------------------------

    /** Newest first, keyset-paged on (settled_on, id). status: 'matched' = every line matched, 'exceptions' = at least one line is not. */
    List<Fin022Settlements.Item> list(UUID tenantId, LocalDate from, LocalDate to, String status, LocalDate beforeDay, UUID beforeId, int limit) {
        String sql = "SELECT s.id, s.provider, s.settled_on, s.currency, s.gross_minor, s.fees_minor, s.tax_on_fees_minor, s.net_minor, " +
                "(SELECT count(*) FROM gateway_settlement_lines l WHERE l.tenant_id = s.tenant_id AND l.settlement_id = s.id AND l.match_status = 'matched') AS matched, " +
                "(SELECT count(*) FROM gateway_settlement_lines l WHERE l.tenant_id = s.tenant_id AND l.settlement_id = s.id AND l.match_status <> 'matched') AS exceptions " +
                "FROM gateway_settlements s WHERE s.tenant_id = ? AND s.settled_on BETWEEN ? AND ? " +
                (beforeDay == null ? "" : "AND (s.settled_on, s.id) < (?, ?) ") +
                ("matched".equals(status) ? "AND NOT EXISTS (SELECT 1 FROM gateway_settlement_lines l WHERE l.tenant_id = s.tenant_id AND l.settlement_id = s.id AND l.match_status <> 'matched') " : "") +
                ("exceptions".equals(status) ? "AND EXISTS (SELECT 1 FROM gateway_settlement_lines l WHERE l.tenant_id = s.tenant_id AND l.settlement_id = s.id AND l.match_status <> 'matched') " : "") +
                "ORDER BY s.settled_on DESC, s.id DESC LIMIT ?";
        List<Object> args = new ArrayList<>(List.of(tenantId, from, to));
        if (beforeDay != null) {
            args.add(beforeDay);
            args.add(beforeId);
        }
        args.add(limit);
        return jdbc.query(sql, (rs, i) -> new Fin022Settlements.Item(rs.getObject("id", UUID.class), rs.getString("provider"), rs.getObject("settled_on", LocalDate.class),
                rs.getString("currency"), rs.getLong("gross_minor"), rs.getLong("fees_minor"), rs.getLong("tax_on_fees_minor"), rs.getLong("net_minor"),
                rs.getInt("matched"), rs.getInt("exceptions")), args.toArray());
    }

    boolean exists(UUID tenantId, UUID settlementId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM gateway_settlements WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, settlementId));
    }

    List<Fin022Settlements.Line> lines(UUID tenantId, UUID settlementId, String status) {
        return jdbc.query("SELECT id, gateway_ref, kind, amount_minor, fee_minor, tax_minor, match_status, payment_id, nabd_amount_minor FROM gateway_settlement_lines " +
                        "WHERE tenant_id = ? AND settlement_id = ? " + (status == null ? "" : "AND match_status = ? ") + "ORDER BY match_status = 'matched', gateway_ref, id",
                (rs, i) -> new Fin022Settlements.Line(rs.getObject("id", UUID.class), rs.getString("gateway_ref"), rs.getString("kind"), rs.getLong("amount_minor"),
                        rs.getLong("fee_minor"), rs.getLong("tax_minor"), rs.getString("match_status"), rs.getObject("payment_id", UUID.class),
                        rs.getObject("nabd_amount_minor") == null ? null : rs.getLong("nabd_amount_minor")),
                status == null ? new Object[]{tenantId, settlementId} : new Object[]{tenantId, settlementId, status});
    }

    private static final String UNSETTLED_FROM = "FROM invoice_payments p JOIN invoices i ON i.id = p.invoice_id WHERE p.tenant_id = ? AND p.kind = 'payment' AND p.gateway IS NOT NULL " +
            "AND p.gateway_ref IS NOT NULL AND p.recorded_at < ? AND NOT EXISTS (SELECT 1 FROM gateway_settlement_lines l WHERE l.tenant_id = p.tenant_id AND l.kind = 'payment' AND l.gateway_ref = p.gateway_ref)";

    /** Gateway payments recorded before {@code cutoff} that no settlement line names, oldest first. */
    List<Fin022Settlements.Unsettled> unsettled(UUID tenantId, Instant cutoff, int limit) {
        return jdbc.query("SELECT p.id, p.invoice_id, p.gateway, p.gateway_ref, p.method, " + PAYMENT_MINOR + " AS minor, COALESCE(p.currency, i.currency) AS currency, p.recorded_at " +
                        UNSETTLED_FROM + " ORDER BY p.recorded_at, p.id LIMIT ?",
                (rs, i) -> new Fin022Settlements.Unsettled(rs.getObject("id", UUID.class), rs.getObject("invoice_id", UUID.class), rs.getString("gateway"), rs.getString("gateway_ref"),
                        rs.getString("method"), rs.getLong("minor"), rs.getString("currency"), rs.getTimestamp("recorded_at").toInstant()), tenantId, java.sql.Timestamp.from(cutoff), limit);
    }

    int unsettledCount(UUID tenantId, Instant cutoff) {
        return jdbc.queryForObject("SELECT count(*) " + UNSETTLED_FROM, Integer.class, tenantId, java.sql.Timestamp.from(cutoff));
    }

    /** Day close: gateway collections and refunds of the clinic day, and what the gateway settled that day. */
    Fin022Settlements.DayCloseGateway dayClose(UUID tenantId, Instant start, Instant end, LocalDate day, Instant unsettledCutoff) {
        long collected = 0, refunded = 0;
        int count = 0;
        var rows = jdbc.queryForList("SELECT p.kind, COALESCE(SUM(abs(" + PAYMENT_MINOR + ")), 0) AS minor, count(*) AS n FROM invoice_payments p " +
                "WHERE p.tenant_id = ? AND p.gateway IS NOT NULL AND p.recorded_at >= ? AND p.recorded_at < ? GROUP BY p.kind",
                tenantId, java.sql.Timestamp.from(start), java.sql.Timestamp.from(end));
        for (var r : rows) {
            if ("payment".equals(r.get("kind"))) {
                collected = ((Number) r.get("minor")).longValue();
                count = ((Number) r.get("n")).intValue();
            } else {
                refunded = ((Number) r.get("minor")).longValue();
            }
        }
        var s = jdbc.queryForMap("SELECT COALESCE(SUM(net_minor), 0) AS net, count(*) AS n FROM gateway_settlements WHERE tenant_id = ? AND settled_on = ?", tenantId, day);
        int exceptions = jdbc.queryForObject("SELECT count(*) FROM gateway_settlement_lines l JOIN gateway_settlements s ON s.id = l.settlement_id " +
                "WHERE l.tenant_id = ? AND s.settled_on = ? AND l.match_status <> 'matched'", Integer.class, tenantId, day);
        return new Fin022Settlements.DayCloseGateway(collected, count, refunded, ((Number) s.get("net")).longValue(), ((Number) s.get("n")).intValue(), exceptions,
                unsettledCount(tenantId, unsettledCutoff));
    }
}

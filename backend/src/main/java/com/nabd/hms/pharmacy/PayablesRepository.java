package com.nabd.hms.pharmacy;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** PHL-028: reads and writes over goods_receipts (the supplier bills), supplier_payments, their allocations and the PHL-009 debit notes. */
@Repository
class PayablesRepository {

    /** A posted receipt that has a supplier. amount = the supplier's invoice total when recorded, else the receipt subtotal. */
    record BillRow(UUID id, UUID supplierId, String supplierName, String billNumber, LocalDate billDate, LocalDate dueDate, BigDecimal subtotal,
                   BigDecimal billTotal, BigDecimal variancePct, String matchStatus, BigDecimal allocated) {
        BigDecimal amount() {
            return billTotal != null ? billTotal : subtotal;
        }
    }

    record PaymentTotals(BigDecimal paid, BigDecimal allocated) {
    }

    record ExportRow(String kind, LocalDate date, String supplier, String reference, String method, BigDecimal amount, String matchStatus, BigDecimal variancePct) {
    }

    private static final String BILL_SELECT = "SELECT g.id, g.supplier_id, g.supplier_name_snapshot, g.bill_number, g.bill_date, g.due_date, g.subtotal, " +
            "g.bill_total, g.bill_variance_pct, g.match_status, COALESCE((SELECT SUM(a.amount) FROM supplier_payment_allocations a " +
            "JOIN supplier_payments p ON p.id = a.payment_id WHERE a.tenant_id = g.tenant_id AND a.receipt_id = g.id AND p.paid_at < ?), 0) AS allocated " +
            "FROM goods_receipts g WHERE g.tenant_id = ? AND g.status = 'posted' AND g.supplier_id IS NOT NULL ";

    private final JdbcTemplate jdbc;

    PayablesRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static BillRow bill(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new BillRow(rs.getObject("id", UUID.class), rs.getObject("supplier_id", UUID.class), rs.getString("supplier_name_snapshot"),
                rs.getString("bill_number"), rs.getDate("bill_date").toLocalDate(), rs.getDate("due_date") == null ? null : rs.getDate("due_date").toLocalDate(),
                rs.getBigDecimal("subtotal"), rs.getBigDecimal("bill_total"), rs.getBigDecimal("bill_variance_pct"), rs.getString("match_status"),
                rs.getBigDecimal("allocated"));
    }

    /** Bills dated up to asOf, payments counted when paid before the instant. Oldest first. */
    List<BillRow> bills(UUID tenantId, UUID supplierId, LocalDate asOf, Instant before) {
        String sql = BILL_SELECT + "AND g.bill_date <= ? " + (supplierId == null ? "" : "AND g.supplier_id = ? ") + "ORDER BY g.bill_date, g.posted_at, g.id";
        Object[] args = supplierId == null ? new Object[]{Timestamp.from(before), tenantId, Date.valueOf(asOf)}
                : new Object[]{Timestamp.from(before), tenantId, Date.valueOf(asOf), supplierId};
        return jdbc.query(sql, (rs, i) -> bill(rs), args);
    }

    Map<UUID, PaymentTotals> paymentTotals(UUID tenantId, Instant before) {
        return jdbc.query("SELECT p.supplier_id, SUM(p.amount) AS paid, COALESCE(SUM(al.s), 0) AS alloc FROM supplier_payments p " +
                        "LEFT JOIN (SELECT payment_id, SUM(amount) AS s FROM supplier_payment_allocations WHERE tenant_id = ? GROUP BY payment_id) al ON al.payment_id = p.id " +
                        "WHERE p.tenant_id = ? AND p.paid_at < ? GROUP BY p.supplier_id",
                (rs, i) -> Map.entry(rs.getObject(1, UUID.class), new PaymentTotals(rs.getBigDecimal(2), rs.getBigDecimal(3))), tenantId, tenantId, Timestamp.from(before))
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    Map<UUID, BigDecimal> debitNotes(UUID tenantId, Instant before) {
        return jdbc.query("SELECT supplier_id, SUM(value) FROM supplier_returns WHERE tenant_id = ? AND status = 'posted' AND supplier_id IS NOT NULL " +
                        "AND created_at < ? GROUP BY supplier_id", (rs, i) -> Map.entry(rs.getObject(1, UUID.class), rs.getBigDecimal(2)), tenantId, Timestamp.from(before))
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    Map<UUID, String> supplierNames(UUID tenantId) {
        return jdbc.query("SELECT id, name FROM suppliers WHERE tenant_id = ?", (rs, i) -> Map.entry(rs.getObject(1, UUID.class), rs.getString(2)), tenantId)
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** payment_terms_days of the supplier, empty when there is no such supplier of the tenant. */
    Optional<Integer> paymentTerms(UUID tenantId, UUID supplierId) {
        return jdbc.queryForList("SELECT payment_terms_days FROM suppliers WHERE tenant_id = ? AND id = ?", Integer.class, tenantId, supplierId).stream().findFirst();
    }

    BigDecimal tolerancePct(UUID tenantId) {
        return jdbc.queryForList("SELECT payables_tolerance_pct FROM pharmacy_settings WHERE tenant_id = ?", BigDecimal.class, tenantId).stream().findFirst()
                .orElse(new BigDecimal("1.00"));
    }

    /** Locks the receipts (in id order, so two payments cannot deadlock) and returns them with what is allocated so far (all time). */
    List<BillRow> lockBills(UUID tenantId, List<UUID> ids) {
        jdbc.queryForList("SELECT id FROM goods_receipts WHERE tenant_id = ? AND id = ANY(?) ORDER BY id FOR UPDATE", UUID.class, tenantId, ids.toArray(UUID[]::new));
        return jdbc.query("SELECT g.id, g.supplier_id, g.supplier_name_snapshot, g.bill_number, g.bill_date, g.due_date, g.subtotal, g.bill_total, " +
                        "g.bill_variance_pct, g.match_status, COALESCE((SELECT SUM(a.amount) FROM supplier_payment_allocations a WHERE a.tenant_id = g.tenant_id AND a.receipt_id = g.id), 0) AS allocated " +
                        "FROM goods_receipts g WHERE g.tenant_id = ? AND g.status = 'posted' AND g.supplier_id IS NOT NULL AND g.id = ANY(?)",
                (rs, i) -> bill(rs), tenantId, ids.toArray(UUID[]::new));
    }

    void setBill(UUID tenantId, UUID receiptId, BigDecimal billTotal, BigDecimal variancePct, String matchStatus, LocalDate dueDate) {
        jdbc.update("UPDATE goods_receipts SET bill_total = ?, bill_variance_pct = ?, match_status = ?, due_date = ? WHERE tenant_id = ? AND id = ?",
                billTotal, variancePct, matchStatus, Date.valueOf(dueDate), tenantId, receiptId);
    }

    UUID insertPayment(UUID tenantId, UUID supplierId, BigDecimal amount, String method, String reference, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO supplier_payments (tenant_id, supplier_id, amount, method, reference, recorded_by) VALUES (?,?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, supplierId, amount, method, reference, staffId);
    }

    Instant paidAt(UUID tenantId, UUID paymentId) {
        return jdbc.queryForObject("SELECT paid_at FROM supplier_payments WHERE tenant_id = ? AND id = ?", Timestamp.class, tenantId, paymentId).toInstant();
    }

    void insertAllocation(UUID tenantId, UUID paymentId, UUID receiptId, BigDecimal amount) {
        jdbc.update("INSERT INTO supplier_payment_allocations (tenant_id, payment_id, receipt_id, amount) VALUES (?,?,?,?)", tenantId, paymentId, receiptId, amount);
    }

    /** Bills dated in [from, to), payments paid and debit notes posted in [fromAt, toAt): what a month of the supplier ledger holds. */
    List<ExportRow> ledger(UUID tenantId, LocalDate from, LocalDate to, Instant fromAt, Instant toAt, java.time.ZoneId zone) {
        List<ExportRow> rows = new java.util.ArrayList<>(jdbc.query("SELECT supplier_name_snapshot, bill_number, bill_date, COALESCE(bill_total, subtotal) AS amount, match_status, bill_variance_pct " +
                "FROM goods_receipts WHERE tenant_id = ? AND status = 'posted' AND bill_date >= ? AND bill_date < ? ORDER BY bill_date, posted_at",
                (rs, i) -> new ExportRow("bill", rs.getDate("bill_date").toLocalDate(), rs.getString(1), rs.getString(2), "", rs.getBigDecimal("amount"),
                        rs.getString("match_status"), rs.getBigDecimal("bill_variance_pct")), tenantId, Date.valueOf(from), Date.valueOf(to)));
        rows.addAll(jdbc.query("SELECT s.name, p.reference, p.method, p.amount, p.paid_at FROM supplier_payments p JOIN suppliers s ON s.id = p.supplier_id " +
                "WHERE p.tenant_id = ? AND p.paid_at >= ? AND p.paid_at < ? ORDER BY p.paid_at",
                (rs, i) -> new ExportRow("payment", rs.getTimestamp(5).toInstant().atZone(zone).toLocalDate(), rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getBigDecimal(4), "", null), tenantId, Timestamp.from(fromAt), Timestamp.from(toAt)));
        rows.addAll(jdbc.query("SELECT supplier_name_snapshot, debit_note_number, value, created_at FROM supplier_returns " +
                "WHERE tenant_id = ? AND status = 'posted' AND created_at >= ? AND created_at < ? ORDER BY created_at",
                (rs, i) -> new ExportRow("debit_note", rs.getTimestamp(4).toInstant().atZone(zone).toLocalDate(), rs.getString(1), rs.getString(2), "",
                        rs.getBigDecimal(3), "", null), tenantId, Timestamp.from(fromAt), Timestamp.from(toAt)));
        return rows;
    }
}

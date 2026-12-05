package com.nabd.hms.pharmacy;

import com.nabd.hms.pharmacy.dto.PharmacyReportDtos;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** PHL-030: report reads over stock_batches and the pharmacy_daily_rollups (never the movement log), and the rollup recompute. */
@Repository
class PharmacyReportRepository {

    private static final String SALE = "('dispense', 'sale', 'restock', 'return_in')";

    private final JdbcTemplate jdbc;

    PharmacyReportRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Recomputes one clinic day of one item from the immutable movement log, so a replay writes the same numbers. */
    void recompute(UUID tenantId, UUID itemId, LocalDate day, Instant from, Instant to) {
        jdbc.update("INSERT INTO pharmacy_daily_rollups (tenant_id, day, item_id, qty_sold, net_sales, cogs, returns, write_offs) " +
                "SELECT ?, ?, ?, COALESCE(SUM(-m.delta) FILTER (WHERE m.kind IN " + SALE + "), 0), " +
                "COALESCE(SUM(-m.delta * COALESCE((SELECT li.unit_price FROM invoice_line_items li WHERE li.invoice_id = m.invoice_id AND li.charge_code = c.code LIMIT 1), c.base_amount)) " +
                "FILTER (WHERE m.kind IN " + SALE + "), 0), " +
                "COALESCE(SUM(-m.delta * COALESCE(b.purchase_rate, 0)) FILTER (WHERE m.kind IN " + SALE + "), 0), " +
                "COALESCE(SUM(m.delta) FILTER (WHERE m.kind IN ('restock', 'return_in')), 0), " +
                "COALESCE(SUM(-m.delta * COALESCE(b.purchase_rate, 0)) FILTER (WHERE m.kind = 'write_off'), 0) " +
                "FROM charge_catalogue c LEFT JOIN pharmacy_stock_movements m ON m.tenant_id = c.tenant_id AND m.item_id = c.id " +
                "AND m.occurred_at >= ? AND m.occurred_at < ? LEFT JOIN stock_batches b ON b.id = m.batch_id " +
                "WHERE c.tenant_id = ? AND c.id = ? " +
                "ON CONFLICT (tenant_id, day, item_id) DO UPDATE SET qty_sold = EXCLUDED.qty_sold, net_sales = EXCLUDED.net_sales, " +
                "cogs = EXCLUDED.cogs, returns = EXCLUDED.returns, write_offs = EXCLUDED.write_offs, updated_at = now()",
                tenantId, Date.valueOf(day), itemId, Timestamp.from(from), Timestamp.from(to), tenantId, itemId);
    }

    /** Saleable units on hand (active and not expired) per batch with exact extended values. */
    record BatchLine(UUID itemId, String itemName, String scheduleClass, UUID batchId, String batchNo, LocalDate expiry, long qty,
                     java.math.BigDecimal cost, java.math.BigDecimal mrp) {
    }

    List<BatchLine> batches(UUID tenantId) {
        return jdbc.query("SELECT b.item_id, c.name, COALESCE(p.schedule_class, 'OTC') AS schedule_class, b.id, b.batch_no, b.expiry_date, b.qty_on_hand, " +
                        "b.qty_on_hand * COALESCE(b.purchase_rate, 0) AS cost, b.qty_on_hand * COALESCE(b.mrp, 0) AS mrp " +
                        "FROM stock_batches b JOIN charge_catalogue c ON c.id = b.item_id " +
                        "LEFT JOIN pharmacy_item_profiles p ON p.item_id = b.item_id AND p.tenant_id = b.tenant_id " +
                        "WHERE b.tenant_id = ? AND b.qty_on_hand > 0 AND b.status = 'active' AND (b.expiry_date IS NULL OR b.expiry_date >= current_date) " +
                        "ORDER BY lower(c.name), b.expiry_date NULLS LAST, b.id",
                (rs, i) -> new BatchLine(rs.getObject("item_id", UUID.class), rs.getString("name"), rs.getString("schedule_class"),
                        rs.getObject("id", UUID.class), rs.getString("batch_no"),
                        rs.getDate("expiry_date") == null ? null : rs.getDate("expiry_date").toLocalDate(), rs.getLong("qty_on_hand"),
                        rs.getBigDecimal("cost"), rs.getBigDecimal("mrp")),
                tenantId);
    }

    /** groupBy is already whitelisted by the caller: item | supplier | day. Supplier = the item's preferred supplier. */
    List<PharmacyReportDtos.SalesRow> sales(UUID tenantId, LocalDate from, LocalDate to, String groupBy) {
        String key = switch (groupBy) {
            case "supplier" -> "COALESCE(s.id::text, 'none')";
            case "day" -> "r.day::text";
            default -> "r.item_id::text";
        };
        String label = switch (groupBy) {
            case "supplier" -> "COALESCE(s.name, 'No supplier')";
            case "day" -> "r.day::text";
            default -> "c.name";
        };
        return jdbc.query("SELECT " + key + " AS k, " + label + " AS l, SUM(r.qty_sold) AS qty, SUM(r.returns) AS ret, SUM(r.net_sales) AS sales, " +
                        "SUM(r.cogs) AS cogs, SUM(r.write_offs) AS wo FROM pharmacy_daily_rollups r JOIN charge_catalogue c ON c.id = r.item_id " +
                        "LEFT JOIN pharmacy_item_profiles p ON p.item_id = r.item_id AND p.tenant_id = r.tenant_id " +
                        "LEFT JOIN suppliers s ON s.id = p.preferred_supplier_id AND s.tenant_id = r.tenant_id " +
                        "WHERE r.tenant_id = ? AND r.day BETWEEN ? AND ? GROUP BY 1, 2 " +
                        ("day".equals(groupBy) ? "ORDER BY 1" : "ORDER BY SUM(r.net_sales) DESC, 2"),
                (rs, i) -> new PharmacyReportDtos.SalesRow(rs.getString("k"), rs.getString("l"), rs.getLong("qty"), rs.getLong("ret"),
                        rs.getBigDecimal("sales"), rs.getBigDecimal("cogs"), rs.getBigDecimal("sales").subtract(rs.getBigDecimal("cogs")),
                        rs.getBigDecimal("wo")),
                tenantId, Date.valueOf(from), Date.valueOf(to));
    }

    /** Signed Rx with in-house items (the worklist entry, one per visit) per doctor, and how many had a live dispense (worklist, Rx or checkout invoice). */
    List<PharmacyReportDtos.AttachRow> attach(UUID tenantId, Instant from, Instant to) {
        return jdbc.query("SELECT w.doctor_id, s.name, count(*) AS signed, count(*) FILTER (WHERE EXISTS (SELECT 1 FROM dispenses d " +
                        "LEFT JOIN invoices i ON i.id = d.invoice_id AND i.tenant_id = d.tenant_id " +
                        "WHERE d.tenant_id = w.tenant_id AND d.status <> 'reversed' AND (d.worklist_entry_id = w.id OR d.prescription_id = w.prescription_id " +
                        "OR i.queue_entry_id = w.queue_entry_id))) AS dispensed " +
                        "FROM pharmacy_worklist_entries w LEFT JOIN staff s ON s.id = w.doctor_id " +
                        "WHERE w.tenant_id = ? AND w.signed_at >= ? AND w.signed_at < ? AND w.status <> 'cancelled' " +
                        "GROUP BY w.doctor_id, s.name ORDER BY count(*) DESC, s.name",
                (rs, i) -> new PharmacyReportDtos.AttachRow(rs.getString("doctor_id"), rs.getString("name"), rs.getLong("signed"), rs.getLong("dispensed"), null),
                tenantId, Timestamp.from(from), Timestamp.from(to));
    }
}

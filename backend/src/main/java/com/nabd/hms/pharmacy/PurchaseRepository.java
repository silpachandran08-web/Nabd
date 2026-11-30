package com.nabd.hms.pharmacy;

import com.nabd.hms.pharmacy.dto.PurchaseDtos;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PHL-025: suppliers, the item's supplier link, the daily sales rollup and draft purchase orders. */
@Repository
class PurchaseRepository {

    /** Movement kinds that are sales: dispense and counter sale out, an invoice restock or patient return back in (net). */
    static final String SALE_KINDS = "('dispense', 'sale', 'restock', 'return_in')";

    private static final RowMapper<PurchaseDtos.Supplier> SUPPLIER = (rs, i) -> new PurchaseDtos.Supplier(rs.getObject("id", UUID.class),
            rs.getString("name"), rs.getString("gstin"), rs.getString("vat_no"), rs.getString("drug_licence"), rs.getString("phone"), rs.getString("email"), rs.getInt("payment_terms_days"),
            rs.getInt("lead_time_days"), rs.getBoolean("active"));

    private final JdbcTemplate jdbc;

    PurchaseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    UUID insertSupplier(UUID tenantId, String name, String gstin, String vatNo, String licence, String phone, String email, int terms, int leadTime) {
        return jdbc.queryForObject("INSERT INTO suppliers (tenant_id, name, gstin, vat_no, drug_licence, phone, email, payment_terms_days, lead_time_days) " +
                "VALUES (?,?,?,?,?,?,?,?,?) RETURNING id", UUID.class, tenantId, name, gstin, vatNo, licence, phone, email, terms, leadTime);
    }

    List<PurchaseDtos.Supplier> suppliers(UUID tenantId) {
        return jdbc.query("SELECT * FROM suppliers WHERE tenant_id = ? ORDER BY lower(name)", SUPPLIER, tenantId);
    }

    Optional<PurchaseDtos.Supplier> supplier(UUID tenantId, UUID id) {
        return jdbc.query("SELECT * FROM suppliers WHERE tenant_id = ? AND id = ?", SUPPLIER, tenantId, id).stream().findFirst();
    }

    /** 0 when the item has no pharmacy profile in this tenant. */
    int setItemSupplier(UUID tenantId, UUID itemId, UUID supplierId, Integer packSize, Integer leadTime) {
        return jdbc.update("UPDATE pharmacy_item_profiles SET preferred_supplier_id = ?, supplier_pack_size = ?, lead_time_days = ? " +
                "WHERE tenant_id = ? AND item_id = ?", supplierId, packSize, leadTime, tenantId, itemId);
    }

    /** Recomputes one clinic day of one item from the immutable movement log, so a replay writes the same number. */
    void recomputeDailySales(UUID tenantId, UUID itemId, LocalDate day, Instant from, Instant to) {
        jdbc.update("INSERT INTO pharmacy_item_daily_sales (tenant_id, day, item_id, qty_out) " +
                "SELECT ?, ?, ?, -COALESCE(SUM(delta), 0) FROM pharmacy_stock_movements " +
                "WHERE tenant_id = ? AND item_id = ? AND kind IN " + SALE_KINDS + " AND occurred_at >= ? AND occurred_at < ? " +
                "ON CONFLICT (tenant_id, day, item_id) DO UPDATE SET qty_out = EXCLUDED.qty_out, updated_at = now()",
                tenantId, java.sql.Date.valueOf(day), itemId, tenantId, itemId, Timestamp.from(from), Timestamp.from(to));
    }

    /** One row per in-house active item with a reorder level: what the formula needs, all from rollups and cached on-hand. */
    record Candidate(UUID itemId, String itemName, int reorderLevel, int onHand, int onOrder, int sold30, int leadTimeDays, int packSize,
                     UUID supplierId, String supplierName) {
    }

    List<Candidate> candidates(UUID tenantId, LocalDate today, UUID supplierId) {
        return jdbc.query("""
                WITH sales AS (
                  SELECT item_id, GREATEST(0, SUM(qty_out)) AS q FROM pharmacy_item_daily_sales
                   WHERE tenant_id = ? AND day > ? AND day <= ? GROUP BY item_id),
                ordered AS (
                  SELECT l.item_id, SUM(l.qty) AS q FROM purchase_order_lines l JOIN purchase_orders o ON o.id = l.po_id
                   WHERE o.tenant_id = ? AND o.status IN ('draft', 'sent') GROUP BY l.item_id)
                SELECT c.id, c.name, p.reorder_level, COALESCE(c.stock_qty, 0) AS on_hand, COALESCE(o.q, 0) AS on_order,
                       COALESCE(s.q, 0) AS sold30, COALESCE(p.lead_time_days, sp.lead_time_days, 0) AS lead_time,
                       COALESCE(p.supplier_pack_size, 1) AS pack, sp.id AS supplier_id, sp.name AS supplier_name
                  FROM pharmacy_item_profiles p
                  JOIN charge_catalogue c ON c.id = p.item_id
                  LEFT JOIN suppliers sp ON sp.id = p.preferred_supplier_id AND sp.active
                  LEFT JOIN sales s ON s.item_id = p.item_id
                  LEFT JOIN ordered o ON o.item_id = p.item_id
                 WHERE p.tenant_id = ? AND p.reorder_level IS NOT NULL AND c.active AND p.in_house
                   AND (?::uuid IS NULL OR sp.id = ?::uuid)
                 ORDER BY sp.name NULLS LAST, c.name
                """, (rs, i) -> new Candidate(rs.getObject("id", UUID.class), rs.getString("name"), rs.getInt("reorder_level"),
                        rs.getInt("on_hand"), rs.getInt("on_order"), rs.getInt("sold30"), rs.getInt("lead_time"), rs.getInt("pack"),
                        rs.getObject("supplier_id", UUID.class), rs.getString("supplier_name")),
                tenantId, java.sql.Date.valueOf(today.minusDays(30)), java.sql.Date.valueOf(today), tenantId, tenantId, supplierId, supplierId);
    }

    /** Ids of the given items that exist as pharmacy items of this tenant. */
    List<UUID> existingItems(UUID tenantId, UUID[] itemIds) {
        return jdbc.queryForList("SELECT item_id FROM pharmacy_item_profiles WHERE tenant_id = ? AND item_id = ANY(?)", UUID.class, tenantId, itemIds);
    }

    UUID insertOrder(UUID tenantId, PurchaseDtos.Supplier s, int lineCount, UUID createdBy) {
        return jdbc.queryForObject("INSERT INTO purchase_orders (tenant_id, supplier_id, supplier_name, gstin, vat_no, drug_licence, " +
                        "payment_terms_days, line_count, created_by) VALUES (?,?,?,?,?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, s.id(), s.name(), s.gstin(), s.vatNo(), s.drugLicence(), s.paymentTermsDays(), lineCount, createdBy);
    }

    void insertOrderLine(UUID tenantId, UUID poId, int order, UUID itemId, int qty, Integer suggested) {
        jdbc.update("INSERT INTO purchase_order_lines (tenant_id, po_id, line_order, item_id, qty, suggested_qty) VALUES (?,?,?,?,?,?)",
                tenantId, poId, order, itemId, qty, suggested);
    }

    Optional<PurchaseDtos.Order> order(UUID tenantId, UUID id) {
        List<PurchaseDtos.OrderLine> lines = jdbc.query("SELECT l.item_id, c.name, l.qty, l.suggested_qty FROM purchase_order_lines l " +
                        "JOIN charge_catalogue c ON c.id = l.item_id WHERE l.tenant_id = ? AND l.po_id = ? ORDER BY l.line_order",
                (rs, i) -> new PurchaseDtos.OrderLine(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3), (Integer) rs.getObject(4)),
                tenantId, id);
        return jdbc.query("SELECT * FROM purchase_orders WHERE tenant_id = ? AND id = ?", (rs, i) -> new PurchaseDtos.Order(
                rs.getObject("id", UUID.class), rs.getObject("supplier_id", UUID.class), rs.getString("supplier_name"), rs.getString("gstin"),
                rs.getString("vat_no"), rs.getString("drug_licence"), rs.getInt("payment_terms_days"), rs.getString("status"),
                rs.getObject("created_by", UUID.class), rs.getTimestamp("created_at").toInstant(), lines), tenantId, id).stream().findFirst();
    }
}

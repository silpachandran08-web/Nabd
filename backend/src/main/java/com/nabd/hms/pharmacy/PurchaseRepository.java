package com.nabd.hms.pharmacy;

import com.nabd.hms.pharmacy.dto.PurchaseDtos;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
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
                  SELECT l.item_id, SUM(GREATEST(0, l.qty - l.received_qty)) AS q FROM purchase_order_lines l JOIN purchase_orders o ON o.id = l.po_id
                   WHERE o.tenant_id = ? AND o.status IN ('draft', 'approved', 'sent', 'partially_received') GROUP BY l.item_id)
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

    /** True when the PO total reaches the clinic's approval threshold (no threshold set = never). */
    private static final String REQUIRES = "COALESCE(o.total_amount >= (SELECT s.po_approval_threshold FROM pharmacy_settings s WHERE s.tenant_id = o.tenant_id), false)";

    /** The next number of the clinic's financial year; the UPSERT row-locks the counter until the caller's transaction ends, so two creates never share one. */
    int nextSeq(UUID tenantId, String finYear) {
        return jdbc.queryForObject("INSERT INTO purchase_order_counters (tenant_id, fin_year, last_seq) VALUES (?,?,1) " +
                "ON CONFLICT (tenant_id, fin_year) DO UPDATE SET last_seq = purchase_order_counters.last_seq + 1 RETURNING last_seq",
                Integer.class, tenantId, finYear);
    }

    UUID insertOrder(UUID tenantId, PurchaseDtos.Supplier s, int lineCount, UUID createdBy, String poNumber, String finYear, BigDecimal total, String note) {
        return jdbc.queryForObject("INSERT INTO purchase_orders (tenant_id, supplier_id, supplier_name, gstin, vat_no, drug_licence, " +
                        "payment_terms_days, line_count, created_by, po_number, fin_year, total_amount, note) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, s.id(), s.name(), s.gstin(), s.vatNo(), s.drugLicence(), s.paymentTermsDays(), lineCount, createdBy,
                poNumber, finYear, total, note);
    }

    void insertOrderLine(UUID tenantId, UUID poId, int order, UUID itemId, int qty, Integer suggested, BigDecimal rate) {
        jdbc.update("INSERT INTO purchase_order_lines (tenant_id, po_id, line_order, item_id, qty, suggested_qty, rate) VALUES (?,?,?,?,?,?,?)",
                tenantId, poId, order, itemId, qty, suggested, rate);
    }

    Optional<PurchaseDtos.Order> order(UUID tenantId, UUID id) {
        List<PurchaseDtos.OrderLine> lines = jdbc.query("SELECT l.item_id, c.name, l.qty, l.suggested_qty, l.rate, l.received_qty, l.id FROM purchase_order_lines l " +
                        "JOIN charge_catalogue c ON c.id = l.item_id WHERE l.tenant_id = ? AND l.po_id = ? ORDER BY l.line_order",
                (rs, i) -> new PurchaseDtos.OrderLine(rs.getObject(7, UUID.class), rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3), (Integer) rs.getObject(4),
                        rs.getBigDecimal(5), rs.getInt(6)),
                tenantId, id);
        return jdbc.query("SELECT o.*, " + REQUIRES + " AS requires_approval FROM purchase_orders o WHERE o.tenant_id = ? AND o.id = ?", (rs, i) -> new PurchaseDtos.Order(
                rs.getObject("id", UUID.class), rs.getString("po_number"), rs.getObject("supplier_id", UUID.class), rs.getString("supplier_name"), rs.getString("gstin"),
                rs.getString("vat_no"), rs.getString("drug_licence"), rs.getInt("payment_terms_days"), rs.getString("status"),
                rs.getBigDecimal("total_amount"), rs.getString("note"), rs.getBoolean("requires_approval"),
                rs.getObject("created_by", UUID.class), rs.getTimestamp("created_at").toInstant(), rs.getObject("approved_by", UUID.class),
                instant(rs.getTimestamp("approved_at")), instant(rs.getTimestamp("sent_at")), rs.getString("sent_channel"), lines), tenantId, id).stream().findFirst();
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    /** Newest first, at most 200; status null = all. */
    List<PurchaseDtos.OrderSummary> list(UUID tenantId, String status) {
        return jdbc.query("SELECT o.id, o.po_number, o.supplier_name, o.status, o.total_amount, o.line_count, " + REQUIRES + " AS requires_approval, o.created_at " +
                        "FROM purchase_orders o WHERE o.tenant_id = ? AND (?::text IS NULL OR o.status = ?) ORDER BY o.created_at DESC, o.id DESC LIMIT 200",
                (rs, i) -> new PurchaseDtos.OrderSummary(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBigDecimal(5),
                        rs.getInt(6), rs.getBoolean(7), rs.getTimestamp(8).toInstant()), tenantId, status, status);
    }

    /** Row-locks the PO and returns its status, so approve / send / cancel / receive on one PO run one after another. */
    Optional<String> lockStatus(UUID tenantId, UUID id) {
        return jdbc.queryForList("SELECT status FROM purchase_orders WHERE tenant_id = ? AND id = ? FOR UPDATE", String.class, tenantId, id).stream().findFirst();
    }

    UUID createdBy(UUID tenantId, UUID id) {
        return jdbc.queryForObject("SELECT created_by FROM purchase_orders WHERE tenant_id = ? AND id = ?", UUID.class, tenantId, id);
    }

    boolean requiresApproval(UUID tenantId, UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT " + REQUIRES + " FROM purchase_orders o WHERE o.tenant_id = ? AND o.id = ?", Boolean.class, tenantId, id));
    }

    void approve(UUID tenantId, UUID id, UUID by) {
        jdbc.update("UPDATE purchase_orders SET status = 'approved', approved_by = ?, approved_at = now(), updated_at = now() WHERE tenant_id = ? AND id = ?", by, tenantId, id);
    }

    void markSent(UUID tenantId, UUID id, UUID by, String channel, String tokenHash, Instant expires) {
        jdbc.update("UPDATE purchase_orders SET status = 'sent', sent_by = ?, sent_at = now(), sent_channel = ?, view_token_hash = ?, view_expires_at = ?, updated_at = now() " +
                "WHERE tenant_id = ? AND id = ?", by, channel, tokenHash, Timestamp.from(expires), tenantId, id);
    }

    void cancel(UUID tenantId, UUID id, UUID by) {
        jdbc.update("UPDATE purchase_orders SET status = 'cancelled', cancelled_by = ?, cancelled_at = now(), view_token_hash = NULL, updated_at = now() WHERE tenant_id = ? AND id = ?", by, tenantId, id);
    }

    /** Adds paid quantities received on a bill to the PO lines and returns the new status: received when every line is covered, else partially_received. */
    String applyReceipt(UUID tenantId, UUID id, java.util.Map<UUID, Integer> paidByItem) {
        for (var e : paidByItem.entrySet()) {
            // fill the item's lines in order up to each line's qty, so duplicate lines never count one receipt twice
            int left = e.getValue();
            var lines = jdbc.queryForList("SELECT id, qty - received_qty AS room FROM purchase_order_lines WHERE tenant_id = ? AND po_id = ? AND item_id = ? ORDER BY line_order",
                    tenantId, id, e.getKey());
            for (var l : lines) {
                int take = Math.min(left, Math.max(0, ((Number) l.get("room")).intValue()));
                if (take > 0) {
                    jdbc.update("UPDATE purchase_order_lines SET received_qty = received_qty + ? WHERE id = ?", take, l.get("id"));
                    left -= take;
                }
            }
            if (left > 0) {
                throw new com.nabd.hms.common.ApiException(org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT, "po-over-receipt", "More than ordered",
                        "The bill receives more of an item than is still open on this purchase order.");
            }
        }
        return refreshStatus(tenantId, id);
    }

    private String refreshStatus(UUID tenantId, UUID id) {
        String status = Boolean.TRUE.equals(jdbc.queryForObject("SELECT bool_and(received_qty >= qty) FROM purchase_order_lines WHERE tenant_id = ? AND po_id = ?", Boolean.class, tenantId, id))
                ? "received" : "partially_received";
        jdbc.update("UPDATE purchase_orders SET status = ?, updated_at = now() WHERE tenant_id = ? AND id = ?", status, tenantId, id);
        return status;
    }

    /** PHL-027: one PO line as the receive grid needs it. */
    record PoLine(UUID id, UUID itemId, int qty, int receivedQty, BigDecimal rate) {
    }

    List<PoLine> poLines(UUID tenantId, UUID id) {
        return jdbc.query("SELECT id, item_id, qty, received_qty, rate FROM purchase_order_lines WHERE tenant_id = ? AND po_id = ? ORDER BY line_order",
                (rs, i) -> new PoLine(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3), rs.getInt(4), rs.getBigDecimal(5)), tenantId, id);
    }

    String supplierName(UUID tenantId, UUID id) {
        return jdbc.queryForObject("SELECT supplier_name FROM purchase_orders WHERE tenant_id = ? AND id = ?", String.class, tenantId, id);
    }

    /** PHL-027: adds accepted quantities to the named PO lines; a line may never go above its ordered quantity. Returns the new PO status. */
    String applyLineReceipts(UUID tenantId, UUID id, java.util.Map<UUID, Integer> acceptedByLine) {
        for (var e : acceptedByLine.entrySet()) {
            int n = jdbc.update("UPDATE purchase_order_lines SET received_qty = received_qty + ? WHERE tenant_id = ? AND id = ? AND received_qty + ? <= qty",
                    e.getValue(), tenantId, e.getKey(), e.getValue());
            if (n == 0) {
                throw new com.nabd.hms.common.ApiException(org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT, "po-over-receipt", "More than ordered",
                        "The delivery receives more of an item than is still open on this purchase order.");
            }
        }
        return refreshStatus(tenantId, id);
    }

    /** Distinct items on the PO, to refuse a bill line for something that was not ordered. */
    List<UUID> orderItems(UUID tenantId, UUID id) {
        return jdbc.queryForList("SELECT DISTINCT item_id FROM purchase_order_lines WHERE tenant_id = ? AND po_id = ?", UUID.class, tenantId, id);
    }

    UUID supplierOf(UUID tenantId, UUID id) {
        return jdbc.queryForObject("SELECT supplier_id FROM purchase_orders WHERE tenant_id = ? AND id = ?", UUID.class, tenantId, id);
    }

    BigDecimal approvalThreshold(UUID tenantId) {
        return jdbc.queryForList("SELECT po_approval_threshold FROM pharmacy_settings WHERE tenant_id = ?", BigDecimal.class, tenantId).stream().findFirst().orElse(null);
    }

    /** Upsert: a clinic that never opened pharmacy settings has no row yet (mode keeps its 'external' default). */
    void setApprovalThreshold(UUID tenantId, BigDecimal threshold) {
        jdbc.update("INSERT INTO pharmacy_settings (tenant_id, po_approval_threshold) VALUES (?,?) ON CONFLICT (tenant_id) DO UPDATE SET po_approval_threshold = EXCLUDED.po_approval_threshold",
                tenantId, threshold);
    }

    String clinicName(UUID tenantId) {
        return jdbc.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tenantId);
    }

    /** What the supplier is sent to: phone/email of the supplier master row (a business contact). */
    Optional<PurchaseDtos.Supplier> supplierOfOrder(UUID tenantId, UUID id) {
        return supplier(tenantId, supplierOf(tenantId, id));
    }

    /** The PO a public document link names: sent and not expired, else empty. */
    Optional<UUID> byViewToken(UUID tenantId, String tokenHash) {
        return jdbc.queryForList("SELECT id FROM purchase_orders WHERE tenant_id = ? AND view_token_hash = ? AND view_expires_at > now() AND status IN ('sent', 'partially_received', 'received')",
                UUID.class, tenantId, tokenHash).stream().findFirst();
    }
}

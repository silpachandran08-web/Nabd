package com.nabd.hms.pharmacy;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** PHL-021: tax inputs on pharmacy_item_profiles. */
@Repository
class PharmacyTaxInputsRepository {

    record Row(Boolean priceInclusive, boolean zeroRated) {
    }

    private final JdbcTemplate jdbc;

    PharmacyTaxInputsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Map<UUID, Row> inputs(UUID tenantId, Collection<UUID> ids) {
        Map<UUID, Row> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT item_id, price_inclusive_of_tax, zero_rated FROM pharmacy_item_profiles WHERE tenant_id = ? AND item_id = ANY (?)",
                rs -> {
                    out.put(rs.getObject("item_id", UUID.class), new Row((Boolean) rs.getObject("price_inclusive_of_tax"), rs.getBoolean("zero_rated")));
                }, tenantId, ids.toArray(UUID[]::new));
        return out;
    }

    /** PHL-001: what decides whether an item is prescription-only: the catalogue flag, its schedule class and its linked drug. */
    record RxFacts(UUID id, boolean isRx, String drugId, String scheduleClass) {
    }

    java.util.List<RxFacts> rxFacts(UUID tenantId, Collection<UUID> ids) {
        return jdbc.query("SELECT c.id, COALESCE(c.is_rx, false) AS is_rx, c.drug_id, p.schedule_class FROM charge_catalogue c " +
                        "LEFT JOIN pharmacy_item_profiles p ON p.tenant_id = c.tenant_id AND p.item_id = c.id WHERE c.tenant_id = ? AND c.id = ANY (?)",
                (rs, i) -> new RxFacts(rs.getObject("id", UUID.class), rs.getBoolean("is_rx"), rs.getString("drug_id"), rs.getString("schedule_class")),
                tenantId, ids.toArray(UUID[]::new));
    }

    Optional<BigDecimal> mrp(UUID tenantId, UUID itemId) {
        return jdbc.query("SELECT mrp FROM pharmacy_item_profiles WHERE tenant_id = ? AND item_id = ? AND mrp IS NOT NULL",
                (rs, i) -> rs.getBigDecimal(1), tenantId, itemId).stream().findFirst();
    }

    /** Null arguments leave the stored value (PATCH semantics); the HSN copy follows charge_catalogue.hsn_code. */
    void setInputs(UUID tenantId, UUID itemId, Boolean priceInclusive, Boolean zeroRated, BigDecimal mrp) {
        jdbc.update("UPDATE pharmacy_item_profiles SET price_inclusive_of_tax = COALESCE(?, price_inclusive_of_tax), " +
                        "zero_rated = COALESCE(?, zero_rated), mrp = COALESCE(?, mrp), " +
                        "hsn_code = (SELECT hsn_code FROM charge_catalogue WHERE id = ? AND tenant_id = ?) WHERE tenant_id = ? AND item_id = ?",
                priceInclusive, zeroRated, mrp, itemId, tenantId, tenantId, itemId);
    }

    record SoldBatch(UUID itemId, String batchNo, java.time.LocalDate expiry, int qty) {
    }

    /** PHL-019: the batches an invoice's dispense movements came from, earliest expiry first; batches without an expiry (no batch details) are left out. */
    java.util.List<SoldBatch> soldBatches(UUID tenantId, UUID invoiceId) {
        return jdbc.query("SELECT m.item_id, b.batch_no, b.expiry_date, -sum(m.delta) AS qty FROM pharmacy_stock_movements m " +
                        "JOIN stock_batches b ON b.tenant_id = m.tenant_id AND b.id = m.batch_id " +
                        "WHERE m.tenant_id = ? AND m.invoice_id = ? AND m.kind = 'dispense' AND b.expiry_date IS NOT NULL " +
                        "GROUP BY m.item_id, b.batch_no, b.expiry_date ORDER BY b.expiry_date, b.batch_no",
                (rs, i) -> new SoldBatch(rs.getObject("item_id", UUID.class), rs.getString("batch_no"),
                        rs.getObject("expiry_date", java.time.LocalDate.class), rs.getInt("qty")), tenantId, invoiceId);
    }

    Optional<String> licenceJson(UUID tenantId) {
        return jdbc.query("SELECT drug_licence_numbers::text FROM pharmacy_settings WHERE tenant_id = ?",
                (rs, i) -> rs.getString(1), tenantId).stream().findFirst();
    }
}

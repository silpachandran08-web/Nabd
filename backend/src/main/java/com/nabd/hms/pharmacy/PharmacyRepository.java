package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.pharmacy.dto.PharmacyItemWriteRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.pharmacy.PharmacyModels.DispensingItemRow;
import static com.nabd.hms.pharmacy.PharmacyModels.DispensingQueueRow;
import static com.nabd.hms.pharmacy.PharmacyModels.PharmacyItemRow;
import static com.nabd.hms.pharmacy.PharmacyModels.RuleRow;
import static com.nabd.hms.pharmacy.PharmacyModels.SettingsRow;
import static com.nabd.hms.pharmacy.PharmacyModels.StockMovementRow;

/** Pharmacy items are charge_catalogue rows tagged with a non-null stock_qty — no parallel item
 * table, so a dispensed item is automatically a billable Fast Checkout charge (see
 * CheckoutRepository.listActiveCharges/decrementPharmacyStockIfApplicable for the other side). */
@Repository
class PharmacyRepository {

    private static final String CATEGORY = "Pharmacy";

    private final JdbcTemplate jdbc;

    private final ClinicClock clock;

    private final com.nabd.hms.pharmacy.api.ItemCatalogueWriter catalogue; // PLT-036: charge_catalogue rows are written by billing; only stock_qty here

    PharmacyRepository(JdbcTemplate jdbc, ClinicClock clock, com.nabd.hms.pharmacy.api.ItemCatalogueWriter catalogue) {
        this.catalogue = catalogue;
        this.clock = clock;
        this.jdbc = jdbc;
    }

    Optional<String> findMode(UUID tenantId) {
        return jdbc.query("SELECT mode FROM pharmacy_settings WHERE tenant_id = ?",
                (rs, i) -> rs.getString("mode"), tenantId).stream().findFirst();
    }

    Optional<SettingsRow> findSettings(UUID tenantId) {
        return jdbc.query("SELECT mode, mode_changed_at, drug_licence_numbers::text AS lic, pharmacist_in_charge_staff_id, " +
                        "alert_recipient_staff_id FROM pharmacy_settings WHERE tenant_id = ?",
                (rs, i) -> new SettingsRow(rs.getString("mode"),
                        rs.getTimestamp("mode_changed_at") == null ? null : rs.getTimestamp("mode_changed_at").toInstant(),
                        rs.getString("lic"), uuid(rs.getString("pharmacist_in_charge_staff_id")),
                        uuid(rs.getString("alert_recipient_staff_id"))), tenantId).stream().findFirst();
    }

    /** PHL-004: writes the whole settings row; mode_changed_* move only when the mode really changed. */
    void saveSettings(UUID tenantId, String mode, boolean modeChanged, UUID actorId, String licenceJson, UUID inCharge, UUID alertTo) {
        jdbc.update("INSERT INTO pharmacy_settings (tenant_id, mode, mode_changed_at, mode_changed_by, drug_licence_numbers, " +
                        "pharmacist_in_charge_staff_id, alert_recipient_staff_id) " +
                        "VALUES (?, ?, CASE WHEN ? THEN now() END, CASE WHEN ? THEN ?::uuid END, ?::jsonb, ?, ?) " +
                        "ON CONFLICT (tenant_id) DO UPDATE SET mode = EXCLUDED.mode, " +
                        "mode_changed_at = COALESCE(EXCLUDED.mode_changed_at, pharmacy_settings.mode_changed_at), " +
                        "mode_changed_by = COALESCE(EXCLUDED.mode_changed_by, pharmacy_settings.mode_changed_by), " +
                        "drug_licence_numbers = EXCLUDED.drug_licence_numbers, " +
                        "pharmacist_in_charge_staff_id = EXCLUDED.pharmacist_in_charge_staff_id, " +
                        "alert_recipient_staff_id = EXCLUDED.alert_recipient_staff_id, updated_at = now()",
                tenantId, mode, modeChanged, modeChanged, actorId == null ? null : actorId.toString(), licenceJson, inCharge, alertTo);
    }

    private static UUID uuid(String s) {
        return s == null ? null : UUID.fromString(s);
    }

    private static final String ITEM_SELECT =
            "SELECT c.id, c.code, c.name, c.is_rx, c.hsn_code, c.base_amount, c.tax_rate_percent, c.stock_qty, c.active, c.drug_id, " +
                    "COALESCE(p.schedule_class, 'OTC') AS schedule_class, " +
                    "(SELECT max(r.register_type) FROM pharmacy_schedule_rules r WHERE r.schedule_class = p.schedule_class) AS register_type, " +
                    "p.generic_name, p.pack_size, p.unit, COALESCE(p.in_house, true) AS in_house, " +
                    "p.price_inclusive_of_tax, COALESCE(p.zero_rated, false) AS zero_rated, p.mrp, " +
                    "COALESCE(p.cold_chain, false) AS cold_chain, COALESCE(p.returnable, true) AS returnable, p.reorder_level, p.gtin " +
                    "FROM charge_catalogue c LEFT JOIN pharmacy_item_profiles p ON p.item_id = c.id AND p.tenant_id = c.tenant_id ";

    /** @param scheduleClass optional PHL-002 filter (index on tenant_id, schedule_class) */
    List<PharmacyItemRow> listItems(UUID tenantId, String scheduleClass) {
        return jdbc.query(ITEM_SELECT + "WHERE c.tenant_id = ? AND c.stock_qty IS NOT NULL AND (?::text IS NULL OR p.schedule_class = ?) ORDER BY c.name",
                itemMapper(), tenantId, scheduleClass, scheduleClass);
    }

    Optional<PharmacyItemRow> findItem(UUID tenantId, UUID id) {
        return jdbc.query(ITEM_SELECT + "WHERE c.tenant_id = ? AND c.id = ? AND c.stock_qty IS NOT NULL",
                itemMapper(), tenantId, id).stream().findFirst();
    }

    /** V2-004: row lock held to the end of the transaction, so a manual adjustment and a checkout dispense
     * on the same item run one after the other and each sees the other's result. */
    Optional<PharmacyItemRow> lockItem(UUID tenantId, UUID id) {
        return jdbc.query(ITEM_SELECT + "WHERE c.tenant_id = ? AND c.id = ? AND c.stock_qty IS NOT NULL FOR UPDATE OF c",
                itemMapper(), tenantId, id).stream().findFirst();
    }

    /** PHL-003: the one stock write. Guarded, so the balance never goes below zero; empty = no such item or not enough. */
    Optional<Integer> applyDelta(UUID tenantId, UUID id, int delta) {
        return jdbc.query("UPDATE charge_catalogue SET stock_qty = stock_qty + ?, updated_at = now() " +
                        "WHERE tenant_id = ? AND id = ? AND stock_qty IS NOT NULL AND stock_qty + ? >= 0 RETURNING stock_qty",
                (rs, i) -> rs.getInt("stock_qty"), delta, tenantId, id, delta).stream().findFirst();
    }

    /** PHL-010: the stock-take form of {@link #lockItem}: all rows in one statement, locked in id order (no deadlock between two
     * multi-item lockers). Item id -> cached stock_qty; unknown or non-stocked items are absent. */
    java.util.Map<UUID, Integer> lockItems(UUID tenantId, UUID[] ids) {
        java.util.Map<UUID, Integer> out = new java.util.LinkedHashMap<>();
        jdbc.query(con -> {
            var ps = con.prepareStatement("SELECT id, stock_qty FROM charge_catalogue WHERE tenant_id = ? AND id = ANY (?) " +
                    "AND stock_qty IS NOT NULL ORDER BY id FOR UPDATE");
            ps.setObject(1, tenantId);
            ps.setArray(2, con.createArrayOf("uuid", ids));
            return ps;
        }, rs -> {
            out.put(rs.getObject(1, UUID.class), rs.getInt(2));
        });
        return out;
    }

    /** PHL-010: set-based {@link #applyDelta}; guarded, so the number of rows changed is less than ids.length when one would go negative. */
    int applyDeltas(UUID tenantId, UUID[] ids, Integer[] deltas) {
        return jdbc.update(con -> {
            var ps = con.prepareStatement("UPDATE charge_catalogue c SET stock_qty = c.stock_qty + d.delta, updated_at = now() " +
                    "FROM unnest(?::uuid[], ?::int[]) AS d(id, delta) WHERE c.tenant_id = ? AND c.id = d.id AND c.stock_qty IS NOT NULL " +
                    "AND c.stock_qty + d.delta >= 0");
            ps.setArray(1, con.createArrayOf("uuid", ids));
            ps.setArray(2, con.createArrayOf("int4", deltas));
            ps.setObject(3, tenantId);
            return ps;
        });
    }

    Optional<UUID> findStockedItemByCode(UUID tenantId, String code) {
        return jdbc.query("SELECT id FROM charge_catalogue WHERE tenant_id = ? AND code = ? AND stock_qty IS NOT NULL",
                (rs, i) -> UUID.fromString(rs.getString("id")), tenantId, code).stream().findFirst();
    }

    /** ADM-013: a pharmacy item by name, ignoring case; an active one first. */
    Optional<UUID> findItemIdByName(UUID tenantId, String name) {
        return jdbc.query("SELECT id FROM charge_catalogue WHERE tenant_id = ? AND stock_qty IS NOT NULL AND lower(name) = lower(?) " +
                "ORDER BY active DESC, created_at LIMIT 1", (rs, i) -> UUID.fromString(rs.getString("id")), tenantId, name).stream().findFirst();
    }

    Optional<String> scheduleClassOf(UUID tenantId, UUID itemId) {
        return jdbc.query("SELECT schedule_class FROM pharmacy_item_profiles WHERE tenant_id = ? AND item_id = ?",
                (rs, i) -> rs.getString("schedule_class"), tenantId, itemId).stream().findFirst();
    }

    /** PHL-002: class and descriptive fields; a null generic/pack/unit/inHouse leaves the stored value. */
    void upsertProfile(UUID tenantId, UUID itemId, String scheduleClass, String genericName, Integer packSize, String unit, Boolean inHouse) {
        jdbc.update("INSERT INTO pharmacy_item_profiles (item_id, tenant_id, schedule_class, generic_name, pack_size, unit, in_house) " +
                        "VALUES (?,?,?,?,?,?,COALESCE(?, true)) ON CONFLICT (item_id) DO UPDATE SET schedule_class = EXCLUDED.schedule_class, " +
                        "generic_name = COALESCE(?, pharmacy_item_profiles.generic_name), pack_size = COALESCE(?, pharmacy_item_profiles.pack_size), " +
                        "unit = COALESCE(?, pharmacy_item_profiles.unit), in_house = COALESCE(?, pharmacy_item_profiles.in_house)",
                itemId, tenantId, scheduleClass, genericName, packSize, unit, inHouse, genericName, packSize, unit, inHouse);
    }

    /** PHL-011 / PHL-008: null leaves the stored value. */
    void setReturnFlags(UUID tenantId, UUID itemId, Boolean coldChain, Boolean returnable, Integer reorderLevel) {
        jdbc.update("UPDATE pharmacy_item_profiles SET cold_chain = COALESCE(?, cold_chain), returnable = COALESCE(?, returnable), " +
                        "reorder_level = COALESCE(?, reorder_level) WHERE tenant_id = ? AND item_id = ?",
                coldChain, returnable, reorderLevel, tenantId, itemId);
    }

    /** PHL-019: null leaves the stored barcode, "" clears it. A code another item of the clinic holds is a DuplicateKeyException. */
    void setGtin(UUID tenantId, UUID itemId, String gtin) {
        if (gtin != null) {
            jdbc.update("UPDATE pharmacy_item_profiles SET gtin = NULLIF(?, '') WHERE tenant_id = ? AND item_id = ?", gtin, tenantId, itemId);
        }
    }

    /** PHL-019: what the counter can sell: active, stocked, dispensed here. Ordered by name (the client's result order). */
    List<com.nabd.hms.pharmacy.dto.PharmacyItemIndexEntry> itemIndex(UUID tenantId) {
        return jdbc.query("SELECT c.id, c.code, c.name, p.generic_name, p.gtin, c.base_amount, COALESCE(p.schedule_class, 'OTC') AS schedule_class, " +
                        "COALESCE(c.is_rx, false) AS is_rx, c.stock_qty FROM charge_catalogue c " +
                        "LEFT JOIN pharmacy_item_profiles p ON p.item_id = c.id AND p.tenant_id = c.tenant_id " +
                        "WHERE c.tenant_id = ? AND c.stock_qty IS NOT NULL AND c.active AND COALESCE(p.in_house, true) ORDER BY c.name, c.id",
                (rs, i) -> new com.nabd.hms.pharmacy.dto.PharmacyItemIndexEntry(rs.getString("id"), rs.getString("code"), rs.getString("name"),
                        rs.getString("generic_name"), rs.getString("gtin"), rs.getBigDecimal("base_amount"), rs.getString("schedule_class"),
                        rs.getBoolean("is_rx"), rs.getInt("stock_qty")), tenantId);
    }

    /** PHL-035: the highest change_seq of the three synced tables (0 when none): the cursor a snapshot is cut at. */
    long maxChangeSeq(UUID tenantId) {
        Long v = jdbc.queryForObject("SELECT greatest((SELECT max(change_seq) FROM charge_catalogue WHERE tenant_id = ?), " +
                "(SELECT max(change_seq) FROM pharmacy_item_profiles WHERE tenant_id = ?), (SELECT max(change_seq) FROM stock_batches WHERE tenant_id = ?))",
                Long.class, tenantId, tenantId, tenantId);
        return v == null ? 0 : v;
    }

    private static final String SELLABLE = "c.active AND COALESCE(p.in_house, true)";
    private static final String ITEM_FROM = " FROM charge_catalogue c LEFT JOIN pharmacy_item_profiles p ON p.item_id = c.id AND p.tenant_id = c.tenant_id " +
            "WHERE c.tenant_id = ? AND c.stock_qty IS NOT NULL AND ";
    /** Full (since = 0): every row up to the cursor, NULL seq included. Delta: rows changed in (since, seq]. */
    private static String window(String a, String b, boolean full) {
        return full ? "(" + a + " IS NULL OR " + a + " <= ?)" + (b == null ? "" : " AND (" + b + " IS NULL OR " + b + " <= ?)")
                : "((" + a + " > ? AND " + a + " <= ?)" + (b == null ? "" : " OR (" + b + " > ? AND " + b + " <= ?)") + ")";
    }
    private static Object[] bounds(boolean two, boolean full, long since, long seq, UUID tenantId) {
        java.util.List<Object> o = new java.util.ArrayList<>();
        o.add(tenantId);
        for (int i = 0; i < (two ? 2 : 1); i++) { if (!full) o.add(since); o.add(seq); }
        return o.toArray();
    }

    /** PHL-035: sellable items (identity and schedule class) changed in the window. Same sellable rule as {@link #itemIndex}. */
    List<com.nabd.hms.pharmacy.dto.PharmacySnapshotResponse.Item> snapshotItems(UUID tenantId, long since, long seq) {
        boolean full = since == 0;
        return jdbc.query("SELECT c.id, c.code, c.name, p.generic_name, p.gtin, COALESCE(p.schedule_class, 'OTC') AS schedule_class, " +
                "COALESCE(c.is_rx, false) AS is_rx, c.stock_qty" + ITEM_FROM + SELLABLE + " AND " +
                (full ? window("c.change_seq", "p.change_seq", true) : window("c.change_seq", "p.change_seq", false)) + " ORDER BY c.name, c.id",
                (rs, i) -> new com.nabd.hms.pharmacy.dto.PharmacySnapshotResponse.Item(rs.getString("id"), rs.getString("code"), rs.getString("name"),
                        rs.getString("generic_name"), rs.getString("gtin"), rs.getString("schedule_class"), rs.getBoolean("is_rx"), rs.getInt("stock_qty")),
                bounds(true, full, since, seq, tenantId));
    }

    List<com.nabd.hms.pharmacy.dto.PharmacySnapshotResponse.Price> snapshotPrices(UUID tenantId, long since, long seq) {
        boolean full = since == 0;
        return jdbc.query("SELECT c.id, c.base_amount, p.mrp, c.tax_rate_percent, c.tax_category, COALESCE(p.price_inclusive_of_tax, c.tax_inclusive) AS incl, " +
                "COALESCE(p.zero_rated, false) AS zero_rated, COALESCE(p.hsn_code, c.hsn_code) AS hsn, c.effective_from, c.effective_to" +
                ITEM_FROM + SELLABLE + " AND " + window("c.change_seq", "p.change_seq", full) + " ORDER BY c.id",
                (rs, i) -> new com.nabd.hms.pharmacy.dto.PharmacySnapshotResponse.Price(rs.getString("id"), rs.getBigDecimal("base_amount"),
                        rs.getBigDecimal("mrp"), rs.getBigDecimal("tax_rate_percent"), rs.getString("tax_category"), rs.getBoolean("incl"),
                        rs.getBoolean("zero_rated"), rs.getString("hsn"), rs.getObject("effective_from", java.time.LocalDate.class),
                        rs.getObject("effective_to", java.time.LocalDate.class)), bounds(true, full, since, seq, tenantId));
    }

    /** Delta only: items changed in the window that are no longer sellable (deactivated, buy-outside, no longer stocked). */
    List<String> snapshotItemDeletes(UUID tenantId, long since, long seq) {
        return jdbc.queryForList("SELECT c.id::text FROM charge_catalogue c LEFT JOIN pharmacy_item_profiles p ON p.item_id = c.id AND p.tenant_id = c.tenant_id " +
                "WHERE c.tenant_id = ? AND (c.stock_qty IS NULL OR NOT (" + SELLABLE + ")) AND " + window("c.change_seq", "p.change_seq", false) + " ORDER BY c.id",
                String.class, bounds(true, false, since, seq, tenantId));
    }

    /** Active batches with stock (all of them when full, changed ones in a delta). Expired ones ARE sent: the device refuses them by its own date. */
    List<com.nabd.hms.pharmacy.dto.PharmacySnapshotResponse.Batch> snapshotBatches(UUID tenantId, long since, long seq) {
        boolean full = since == 0;
        return jdbc.query("SELECT id, item_id, batch_no, expiry_date, mrp, qty_on_hand, status FROM stock_batches WHERE tenant_id = ? AND status = 'active' " +
                "AND qty_on_hand > 0 AND " + window("change_seq", null, full) + " ORDER BY item_id, expiry_date NULLS LAST, id",
                (rs, i) -> new com.nabd.hms.pharmacy.dto.PharmacySnapshotResponse.Batch(rs.getString("id"), rs.getString("item_id"), rs.getString("batch_no"),
                        rs.getObject("expiry_date", java.time.LocalDate.class), rs.getBigDecimal("mrp"), rs.getInt("qty_on_hand"), rs.getString("status")),
                bounds(false, full, since, seq, tenantId));
    }

    /** Delta only: batches changed in the window that can no longer be sold (quarantined, written off, returned, sold out). */
    List<String> snapshotBatchDeletes(UUID tenantId, long since, long seq) {
        return jdbc.queryForList("SELECT id::text FROM stock_batches WHERE tenant_id = ? AND (status <> 'active' OR qty_on_hand <= 0) AND " +
                window("change_seq", null, false) + " ORDER BY id", String.class, bounds(false, false, since, seq, tenantId));
    }

    List<RuleRow> rulesForMarket(String market) {
        return jdbc.query("SELECT schedule_class, label, requires_rx, register_type, duplicate_rx_copy, retention_years, " +
                        "refill_self_serve_allowed, drug_master_flag, dispense_ack_required, pharmacist_warning FROM pharmacy_schedule_rules WHERE market = ? ORDER BY schedule_class <> 'OTC', schedule_class",
                (rs, i) -> new RuleRow(rs.getString("schedule_class"), rs.getString("label"), rs.getBoolean("requires_rx"),
                        rs.getString("register_type"), rs.getBoolean("duplicate_rx_copy"), (Integer) rs.getObject("retention_years"),
                        rs.getBoolean("refill_self_serve_allowed"), rs.getString("drug_master_flag"),
                        rs.getBoolean("dispense_ack_required"), rs.getBoolean("pharmacist_warning")), market);
    }

    /** PHL-004: lower-cased names of active items this clinic does not dispense (flagged in_house = false). */
    List<String> buyOutsideNames(UUID tenantId) {
        return jdbc.queryForList("SELECT lower(btrim(c.name)) FROM charge_catalogue c JOIN pharmacy_item_profiles p " +
                "ON p.item_id = c.id AND p.tenant_id = c.tenant_id WHERE c.tenant_id = ? AND c.active AND NOT p.in_house ORDER BY 1",
                String.class, tenantId);
    }

    record ReturnFlags(boolean returnable, boolean coldChain, String classLabel, String register) {
    }

    /** PHL-011: the item's return flags and the label / register of its class ({@code classAsSold}, else the current one) in the tenant's market. */
    Optional<ReturnFlags> returnFlags(UUID tenantId, UUID itemId, String classAsSold) {
        return jdbc.query("SELECT p.returnable, p.cold_chain, COALESCE(r.label, ?, p.schedule_class) AS label, r.register_type FROM pharmacy_item_profiles p " +
                        "LEFT JOIN pharmacy_schedule_rules r ON r.schedule_class = COALESCE(?, p.schedule_class) " +
                        "AND r.market = (SELECT trim(t.region_code) FROM tenants t WHERE t.id = p.tenant_id) WHERE p.tenant_id = ? AND p.item_id = ?",
                (rs, i) -> new ReturnFlags(rs.getBoolean("returnable"), rs.getBoolean("cold_chain"), rs.getString("label"), rs.getString("register_type")),
                classAsSold, classAsSold, tenantId, itemId).stream().findFirst();
    }

    String tenantMarket(UUID tenantId) {
        return jdbc.queryForObject("SELECT trim(region_code) FROM tenants WHERE id = ?", String.class, tenantId);
    }

    void setActive(UUID tenantId, UUID id, boolean active) {
        patchItem(tenantId, id, active, null);
    }

    /** CLN-019: map an item to a drug master product; pricing and stock are untouched. */
    void setDrug(UUID tenantId, UUID id, String drugId) {
        patchItem(tenantId, id, null, drugId);
    }

    /** One statement for the two single-column item flags (a null argument leaves its column as it is). */
    private void patchItem(UUID tenantId, UUID id, Boolean active, String drugId) {
        catalogue.patchItem(tenantId, id, active, drugId);
    }

    /** Newest first, keyset on seq (assigned under the item lock, so it is the movement order); the caller passes limit + 1. */
    List<StockMovementRow> listMovements(UUID tenantId, UUID itemId, Long beforeSeq, int limit) {
        return jdbc.query(
                "SELECT m.id, m.seq, m.kind, m.delta, m.qty_before, m.qty_after, m.reason, m.actor_id, s.name AS actor_name, m.occurred_at, " +
                        "m.batch_id, b.batch_no, COALESCE(m.source_type, CASE WHEN m.invoice_id IS NOT NULL THEN 'invoice' END) AS source_type, " +
                        "COALESCE(m.source_id, m.invoice_id) AS source_id " +
                        "FROM pharmacy_stock_movements m LEFT JOIN staff s ON s.id = m.actor_id LEFT JOIN stock_batches b ON b.id = m.batch_id " +
                        "WHERE m.tenant_id = ? AND m.item_id = ? AND (?::bigint IS NULL OR m.seq < ?::bigint) ORDER BY m.seq DESC LIMIT ?",
                (rs, i) -> new StockMovementRow(rs.getObject("id", UUID.class), rs.getLong("seq"), rs.getString("kind"), rs.getInt("delta"),
                        rs.getInt("qty_before"), rs.getInt("qty_after"), rs.getString("reason"), rs.getObject("actor_id", UUID.class),
                        rs.getString("actor_name"), rs.getTimestamp("occurred_at").toInstant(), rs.getObject("batch_id", UUID.class),
                        rs.getString("batch_no"), rs.getString("source_type"), rs.getObject("source_id", UUID.class)),
                tenantId, itemId, beforeSeq, beforeSeq, limit);
    }

    UUID insertItem(UUID tenantId, String code, PharmacyItemWriteRequest req) {
        // PLT-036: billing creates the row; the balance is pharmacy's own column. stock_qty starts at 0: opening stock goes through
        // StockCommands (movement row + audit). is_rx is set by the profile trigger.
        UUID id = catalogue.insertItem(tenantId, code, req.name(), CATEGORY, req.price(), req.taxRatePercentOrZero(),
                req.isRx(), req.hsnCode(), clock.today(tenantId));
        jdbc.update("UPDATE charge_catalogue SET stock_qty = 0 WHERE tenant_id = ? AND id = ?", tenantId, id);
        return id;
    }

    /** Name, price, tax and HSN only. Stock is never written here (V2-004); is_rx follows the schedule class (PHL-002). */
    int updateItem(UUID tenantId, UUID id, PharmacyItemWriteRequest req) {
        return catalogue.updateItem(tenantId, id, req.name(), req.price(), req.taxRatePercentOrZero(), req.hsnCode());
    }

    /** NB-179: signed prescriptions still ahead of checkout, cross-patient — narrow direct query
     * into the clinical schema, same precedent as CheckoutRepository reading procedure_orders. */
    List<DispensingQueueRow> listDispensingQueue(UUID tenantId) {
        return jdbc.query(
                "SELECT pr.id AS prescription_id, pr.queue_entry_id, pr.patient_id, p.name AS patient_name, " +
                        "s.name AS doctor_name, pr.signed_at, q.token_number " +
                        "FROM prescriptions pr " +
                        "JOIN patients p ON p.id = pr.patient_id " +
                        "JOIN staff s ON s.id = pr.doctor_id " +
                        "JOIN queue_entries q ON q.id = pr.queue_entry_id " +
                        "WHERE pr.tenant_id = ? AND pr.status = 'signed' AND q.status != 'completed' " +
                        "ORDER BY pr.signed_at",
                (rs, i) -> new DispensingQueueRow(UUID.fromString(rs.getString("prescription_id")),
                        UUID.fromString(rs.getString("queue_entry_id")), UUID.fromString(rs.getString("patient_id")),
                        rs.getString("patient_name"), rs.getString("doctor_name"), rs.getTimestamp("signed_at").toInstant(), rs.getInt("token_number")),
                tenantId);
    }

    List<DispensingItemRow> listDispensingItems(UUID tenantId, UUID prescriptionId) {
        return jdbc.query(
                // PHA-003: prescription items carry no catalogue link, so stock is matched on the drug name
                // (exact, case-insensitive) against a stocked catalogue item; null = not stock-tracked / no match.
                "SELECT pi.drug_name, pi.dosage, pi.frequency, pi.duration, pi.instructions, " +
                        "(SELECT c.stock_qty FROM charge_catalogue c WHERE c.tenant_id = pi.tenant_id AND c.stock_qty IS NOT NULL " +
                        "AND c.active = true AND lower(btrim(c.name)) = lower(btrim(pi.drug_name)) ORDER BY c.code LIMIT 1) AS stock_qty " +
                        "FROM prescription_items pi WHERE pi.tenant_id = ? AND pi.prescription_id = ? ORDER BY pi.display_order",
                (rs, i) -> new DispensingItemRow(rs.getString("drug_name"), rs.getString("dosage"),
                        rs.getString("frequency"), rs.getString("duration"), rs.getString("instructions"),
                        (Integer) rs.getObject("stock_qty")),
                tenantId, prescriptionId);
    }

    private RowMapper<PharmacyItemRow> itemMapper() {
        return (rs, i) -> new PharmacyItemRow(UUID.fromString(rs.getString("id")), rs.getString("code"),
                rs.getString("name"), rs.getBoolean("is_rx"), rs.getString("hsn_code"), rs.getBigDecimal("base_amount"),
                rs.getBigDecimal("tax_rate_percent"), rs.getInt("stock_qty"), rs.getBoolean("active"), rs.getString("drug_id"),
                rs.getString("schedule_class"), rs.getString("register_type"), rs.getString("generic_name"),
                (Integer) rs.getObject("pack_size"), rs.getString("unit"), rs.getBoolean("in_house"),
                (Boolean) rs.getObject("price_inclusive_of_tax"), rs.getBoolean("zero_rated"), rs.getBigDecimal("mrp"),
                rs.getBoolean("cold_chain"), rs.getBoolean("returnable"), (Integer) rs.getObject("reorder_level"), rs.getString("gtin"));
    }
}

package com.nabd.hms.pharmacy;

import com.nabd.hms.common.Cursor;
import com.nabd.hms.pharmacy.dto.DispenseDtos;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** PHL-014: dispenses (header written at billing time by PHL-018, completed here) and dispense_lines (one per batch the units came from). */
@Repository
class PharmacyDispenseRepository {

    /** The prescriber is the worklist entry's doctor (the entry holds ids only). */
    private static final String HEADER = "SELECT d.id, d.invoice_id, d.status, d.source, d.prescription_id, d.worklist_entry_id, d.patient_id, " +
            "d.prescriber_name, w.doctor_id, d.dispensed_by, d.verified_by, d.verified_at, d.dispensed_at FROM dispenses d " +
            "LEFT JOIN pharmacy_worklist_entries w ON w.id = d.worklist_entry_id AND w.tenant_id = d.tenant_id WHERE d.tenant_id = ? ";

    private static final RowMapper<DispenseDtos.View> HEADER_ROW = (rs, i) -> new DispenseDtos.View(rs.getObject("id", UUID.class),
            rs.getObject("invoice_id", UUID.class), rs.getString("status"), rs.getString("source"), rs.getObject("prescription_id", UUID.class),
            rs.getObject("worklist_entry_id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getString("prescriber_name"),
            rs.getObject("doctor_id", UUID.class), rs.getObject("dispensed_by", UUID.class), rs.getObject("verified_by", UUID.class),
            rs.getTimestamp("verified_at") == null ? null : rs.getTimestamp("verified_at").toInstant(), rs.getTimestamp("dispensed_at").toInstant(), List.of());

    private final JdbcTemplate jdbc;

    PharmacyDispenseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The dispenses row PHL-018's checkout recording made for this invoice. */
    Optional<UUID> idByInvoice(UUID t, UUID invoiceId) {
        return jdbc.query("SELECT id FROM dispenses WHERE tenant_id = ? AND invoice_id = ?", (rs, i) -> rs.getObject(1, UUID.class), t, invoiceId)
                .stream().findFirst();
    }

    /** The newest dispense of a worklist entry (for the one-action replay): id, invoice id, status. */
    Optional<DispenseDtos.Created> latestForEntry(UUID t, UUID entryId) {
        return jdbc.query("SELECT d.id, d.invoice_id, i.invoice_number, d.status FROM dispenses d LEFT JOIN invoices i ON i.tenant_id = d.tenant_id AND i.id = d.invoice_id " +
                "WHERE d.tenant_id = ? AND d.worklist_entry_id = ? ORDER BY d.dispensed_at DESC LIMIT 1",
                (rs, n) -> new DispenseDtos.Created(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4)), t, entryId)
                .stream().findFirst();
    }

    void complete(UUID t, UUID id, UUID prescriptionId, UUID entryId, UUID patientId, String prescriberName, String prescriberRegNo, UUID verifiedBy, java.time.Instant verifiedAt, String status) {
        jdbc.update("UPDATE dispenses SET prescription_id = ?, worklist_entry_id = ?, patient_id = ?, prescriber_name = ?, prescriber_reg_no = ?, verified_by = ?, verified_at = ?, " +
                "status = ? WHERE tenant_id = ? AND id = ?", prescriptionId, entryId, patientId, prescriberName, prescriberRegNo, verifiedBy,
                verifiedAt == null ? null : java.sql.Timestamp.from(verifiedAt), status, t, id);
    }

    /** One row per batch the stock took the invoice's units from (the movements are the truth), linked to its prescription and invoice line. */
    int insertLines(UUID t, UUID dispenseId, UUID invoiceId) {
        return jdbc.update("INSERT INTO dispense_lines (tenant_id, dispense_id, prescription_item_id, item_id, batch_id, qty, schedule_class_snapshot, " +
                "fefo_override_reason, invoice_line_id) SELECT m.tenant_id, ?, li.prescription_item_id, m.item_id, m.batch_id, -m.delta, li.schedule_class, " +
                "m.fefo_override_reason, li.id FROM pharmacy_stock_movements m JOIN invoice_line_items li ON li.tenant_id = m.tenant_id " +
                "AND li.invoice_id = m.invoice_id AND li.charge_catalogue_id = m.item_id WHERE m.tenant_id = ? AND m.invoice_id = ? " +
                "AND m.kind = 'dispense' AND m.batch_id IS NOT NULL", dispenseId, t, invoiceId);
    }

    /** PHL-016: prescription lines the prescriber marked no_substitution (a signed line can no longer change). */
    java.util.Set<UUID> noSubstitution(UUID t, UUID[] prescriptionItemIds) {
        return new java.util.HashSet<>(jdbc.query("SELECT id FROM prescription_items WHERE tenant_id = ? AND id = ANY (?) AND no_substitution",
                (rs, i) -> rs.getObject(1, UUID.class), t, prescriptionItemIds));
    }

    /** PHL-016: stocked, active, in-house, non-controlled items with the same ingredients (id, amount, unit), strength and form as the drug master
     *  product {@code drugId}; none when that product itself is of a controlled class or lacks a strength or form. */
    List<DispenseDtos.Equivalent> equivalents(UUID t, String market, String drugId, UUID exceptItemId) {
        return jdbc.query("WITH sig AS (SELECT di.drug_id, array_agg(di.ingredient_id || '|' || COALESCE(trim_scale(di.amount)::text, '') || '|' || " +
                "COALESCE(di.unit, '') ORDER BY di.ingredient_id) AS s FROM drug_ingredients di GROUP BY di.drug_id) " +
                "SELECT c.id, c.code, c.name, c.stock_qty, c.base_amount FROM drug_master b JOIN sig bs ON bs.drug_id = b.id " +
                "JOIN drug_master d ON d.region = b.region AND d.status = 'active' AND d.strength = b.strength AND d.form = b.form " +
                "JOIN sig ds ON ds.drug_id = d.id AND ds.s = bs.s " +
                "JOIN charge_catalogue c ON c.drug_id = d.id AND c.tenant_id = ? " +
                "LEFT JOIN pharmacy_item_profiles p ON p.item_id = c.id AND p.tenant_id = c.tenant_id " +
                "LEFT JOIN pharmacy_schedule_rules r ON r.market = ? AND r.schedule_class = p.schedule_class " +
                "WHERE b.id = ? AND b.region = ? AND b.strength IS NOT NULL AND b.form IS NOT NULL " +
                "AND c.active AND c.stock_qty > 0 AND COALESCE(p.in_house, true) AND r.register_type IS NULL AND (?::uuid IS NULL OR c.id <> ?::uuid) " +
                "AND NOT EXISTS (SELECT 1 FROM unnest(b.schedule) f JOIN pharmacy_schedule_rules cr ON cr.market = ? AND cr.drug_master_flag = f " +
                "AND cr.register_type IS NOT NULL) ORDER BY c.name, c.code",
                (rs, i) -> new DispenseDtos.Equivalent(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getBigDecimal(5)),
                t, market, drugId, market, exceptItemId, exceptItemId, market);
    }

    /** PHL-016: stamps the dispense lines of the substituted item (all its batch legs) with what it replaced, why and the patient's consent. */
    void markSubstitution(UUID t, UUID dispenseId, UUID prescriptionItemId, UUID itemId, UUID fromItemId, String reason) {
        jdbc.update("UPDATE dispense_lines SET substituted_from_item_id = ?, substitution_reason = ?, substitution_consent = true " +
                "WHERE tenant_id = ? AND dispense_id = ? AND prescription_item_id = ? AND item_id = ?", fromItemId, reason, t, dispenseId, prescriptionItemId, itemId);
    }

    Map<UUID, String> batchNos(UUID t, UUID[] batchIds) {
        Map<UUID, String> out = new HashMap<>();
        jdbc.query("SELECT id, batch_no FROM stock_batches WHERE tenant_id = ? AND id = ANY (?)",
                (RowCallbackHandler) rs -> out.put(rs.getObject(1, UUID.class), rs.getString(2)), t, batchIds);
        return out;
    }

    Optional<DispenseDtos.View> find(UUID t, UUID id) {
        return withLines(t, jdbc.query(HEADER + "AND d.id = ?", HEADER_ROW, t, id)).stream().findFirst();
    }

    /** Newest first, keyset on (dispensed_at, id). */
    List<DispenseDtos.View> forPatient(UUID t, UUID patientId, Cursor before, int limit) {
        Timestamp at = before == null ? null : Timestamp.from(before.createdAt());
        return withLines(t, jdbc.query(HEADER + "AND d.patient_id = ? AND (?::timestamptz IS NULL OR (d.dispensed_at, d.id) < (?::timestamptz, ?::uuid)) " +
                "ORDER BY d.dispensed_at DESC, d.id DESC LIMIT ?", HEADER_ROW, t, patientId, at, at, before == null ? null : before.id(), limit));
    }

    private List<DispenseDtos.View> withLines(UUID t, List<DispenseDtos.View> heads) {
        if (heads.isEmpty()) {
            return heads;
        }
        Map<UUID, List<DispenseDtos.ViewLine>> lines = new LinkedHashMap<>();
        jdbc.query(con -> {
            var ps = con.prepareStatement("SELECT dl.dispense_id, dl.item_id, c.name, dl.batch_id, b.batch_no, dl.qty, dl.schedule_class_snapshot, dl.substituted_from_item_id, dl.substitution_reason, dl.substitution_consent " +
                    "FROM dispense_lines dl JOIN charge_catalogue c ON c.id = dl.item_id AND c.tenant_id = dl.tenant_id " +
                    "JOIN stock_batches b ON b.id = dl.batch_id AND b.tenant_id = dl.tenant_id WHERE dl.tenant_id = ? AND dl.dispense_id = ANY (?) " +
                    "ORDER BY dl.id");
            ps.setObject(1, t);
            ps.setArray(2, con.createArrayOf("uuid", heads.stream().map(DispenseDtos.View::id).toArray(UUID[]::new)));
            return ps;
        }, (RowCallbackHandler) rs -> lines.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>()).add(new DispenseDtos.ViewLine(
                rs.getObject(2, UUID.class), rs.getString(3), rs.getObject(4, UUID.class), rs.getString(5), rs.getInt(6), rs.getString(7), rs.getObject(8, UUID.class), rs.getString(9), rs.getObject(10, Boolean.class))));
        return heads.stream().map(h -> new DispenseDtos.View(h.id(), h.invoiceId(), h.status(), h.source(), h.prescriptionId(), h.worklistEntryId(),
                h.patientId(), h.prescriberName(), h.prescriberId(), h.dispensedBy(), h.verifiedBy(), h.verifiedAt(), h.dispensedAt(), lines.getOrDefault(h.id(), List.of()))).toList();
    }

    boolean patientExists(UUID tenantId, UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM patients WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, patientId));
    }
}

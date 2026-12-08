package com.nabd.hms.pharmacy;

import com.nabd.hms.pharmacy.dto.RegisterDtos;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PHL-022: controlled_register_entries (append-only) and its gapless counter. */
@Repository
class ControlledRegisterRepository {

    /** An IN_H1 stock-movement leg of an invoice that has no register row yet, with everything the row needs from the Rx behind it. */
    record Pending(UUID movementId, UUID itemId, UUID batchId, int qty, Integer balance, UUID patientId, String paperCustomer,
                   String prescriberName, String prescriberRegNo, String rxRef) {
    }

    /** The original row a correction copies; patient fields still ciphertext. */
    record Stored(UUID id, String registerType, UUID itemId, UUID batchId, int qty, Integer runningBalance, byte[] nameEnc, byte[] addressEnc,
                  String prescriberName, String prescriberRegNo, String rxRef, UUID movementId) {
    }

    private final JdbcTemplate jdbc;

    ControlledRegisterRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Per batch leg, oldest first. The Rx link tells where prescriber and patient come from: an e-Rx (signer + registration no), a paper Rx, or none (counter). */
    List<Pending> pendingH1(UUID t, UUID invoiceId) {
        return jdbc.query("SELECT * FROM (SELECT DISTINCT ON (m.id) m.seq, m.id, m.item_id, m.batch_id, -m.delta AS qty, m.qty_after, " +
                "COALESCE(pr.patient_id, i.patient_id) AS patient_id, pp.customer_name, COALESCE(sg.name, pp.prescriber_name) AS prescriber_name, " +
                "COALESCE(pr.signed_by_registration_no, pp.prescriber_reg_no) AS prescriber_reg_no, COALESCE(pr.id, pp.id)::text AS rx_ref " +
                "FROM pharmacy_stock_movements m JOIN invoices i ON i.id = m.invoice_id AND i.tenant_id = m.tenant_id " +
                "JOIN invoice_line_items li ON li.tenant_id = m.tenant_id AND li.invoice_id = m.invoice_id AND li.charge_catalogue_id = m.item_id " +
                "AND li.schedule_class IN ('IN_H1', 'IN_NDPS', 'SA_CONTROLLED', 'AE_CD', 'QA_CD') " +
                "LEFT JOIN prescription_items pi ON pi.id = li.prescription_item_id AND pi.tenant_id = li.tenant_id " +
                "LEFT JOIN prescriptions pr ON pr.id = pi.prescription_id AND pr.tenant_id = pi.tenant_id " +
                "LEFT JOIN staff sg ON sg.id = pr.signed_by AND sg.tenant_id = pr.tenant_id " +
                "LEFT JOIN paper_prescription_lines ppl ON ppl.id = li.paper_rx_line_id AND ppl.tenant_id = li.tenant_id " +
                "LEFT JOIN paper_prescriptions pp ON pp.id = ppl.paper_rx_id AND pp.tenant_id = ppl.tenant_id " +
                "WHERE m.tenant_id = ? AND m.invoice_id = ? AND m.kind = 'dispense' " +
                "AND NOT EXISTS (SELECT 1 FROM controlled_register_entries e WHERE e.tenant_id = m.tenant_id AND e.movement_id = m.id) " +
                "ORDER BY m.id) x ORDER BY x.seq",
                (rs, n) -> new Pending(rs.getObject("id", UUID.class), rs.getObject("item_id", UUID.class), rs.getObject("batch_id", UUID.class),
                        rs.getInt("qty"), rs.getObject("qty_after", Integer.class), rs.getObject("patient_id", UUID.class),
                        rs.getString("customer_name"), rs.getString("prescriber_name"), rs.getString("prescriber_reg_no"), rs.getString("rx_ref")),
                t, invoiceId);
    }

    /**
     * PHL-022: "dispense anyway" units that left the shelf without a stock movement (zero or short stock) are still dispensed, so they still
     * need an H1 row. The discrepancy row's id stands in for the movement id (unique per tenant), so a second call finds it already entered.
     * No batch (none was drawn) and a running balance of 0 (the shelf was empty after the sale).
     */
    List<Pending> pendingShortfallH1(UUID t, UUID invoiceId) {
        // Deterministic pairing without a schema change: the n-th discrepancy of an item (insertion order) belongs to the n-th short line of that item in
        // dispenses.lines, and the m-th element of that item there is the m-th invoice line of the item by display_order (every IN_H1 line is a stocked, recorded line).
        return jdbc.query("WITH sl AS (SELECT d.id AS dispense_id, (e.elem->>'itemId')::uuid AS item_id, " +
                "row_number() OVER (PARTITION BY d.id, e.elem->>'itemId' ORDER BY e.ord) AS item_pos, (e.elem->>'shortQty')::int AS short_qty, " +
                "e.ord FROM dispenses d, jsonb_array_elements(d.lines) WITH ORDINALITY e(elem, ord) WHERE d.tenant_id = ? AND d.invoice_id = ?), " +
                "sls AS (SELECT sl.*, row_number() OVER (PARTITION BY dispense_id, item_id ORDER BY ord) AS short_rank FROM sl WHERE short_qty > 0), " +
                "sdr AS (SELECT sd.*, row_number() OVER (PARTITION BY sd.dispense_id, sd.item_id ORDER BY sd.created_at, sd.id) AS short_rank " +
                "FROM stock_discrepancies sd WHERE sd.tenant_id = ?), " +
                "lir AS (SELECT li.*, row_number() OVER (PARTITION BY li.charge_catalogue_id ORDER BY li.display_order, li.id) AS item_pos " +
                "FROM invoice_line_items li WHERE li.tenant_id = ? AND li.invoice_id = ? AND li.schedule_class = 'IN_H1') " +
                "SELECT sdr.created_at, sdr.id, sdr.item_id, sdr.qty, " +
                "COALESCE(pr.patient_id, i.patient_id) AS patient_id, pp.customer_name, COALESCE(sg.name, pp.prescriber_name) AS prescriber_name, " +
                "COALESCE(pr.signed_by_registration_no, pp.prescriber_reg_no) AS prescriber_reg_no, COALESCE(pr.id, pp.id)::text AS rx_ref " +
                "FROM sdr JOIN sls ON sls.dispense_id = sdr.dispense_id AND sls.item_id = sdr.item_id AND sls.short_rank = sdr.short_rank " +
                "JOIN invoices i ON i.id = ? AND i.tenant_id = sdr.tenant_id " +
                "JOIN lir li ON li.charge_catalogue_id = sdr.item_id AND li.item_pos = sls.item_pos " +
                "LEFT JOIN prescription_items pi ON pi.id = li.prescription_item_id AND pi.tenant_id = li.tenant_id " +
                "LEFT JOIN prescriptions pr ON pr.id = pi.prescription_id AND pr.tenant_id = pi.tenant_id " +
                "LEFT JOIN staff sg ON sg.id = pr.signed_by AND sg.tenant_id = pr.tenant_id " +
                "LEFT JOIN paper_prescription_lines ppl ON ppl.id = li.paper_rx_line_id AND ppl.tenant_id = li.tenant_id " +
                "LEFT JOIN paper_prescriptions pp ON pp.id = ppl.paper_rx_id AND pp.tenant_id = ppl.tenant_id " +
                "WHERE sdr.dispense_id IN (SELECT dispense_id FROM sl) " +
                "AND NOT EXISTS (SELECT 1 FROM controlled_register_entries e WHERE e.tenant_id = sdr.tenant_id AND e.movement_id = sdr.id) " +
                "ORDER BY sdr.created_at, sdr.id",
                (rs, n) -> new Pending(rs.getObject("id", UUID.class), rs.getObject("item_id", UUID.class), null,
                        rs.getInt("qty"), 0, rs.getObject("patient_id", UUID.class),
                        rs.getString("customer_name"), rs.getString("prescriber_name"), rs.getString("prescriber_reg_no"), rs.getString("rx_ref")),
                t, invoiceId, t, t, invoiceId, invoiceId);
    }

    /** PHL-027: the statutory register an item is entered in (by its schedule class and the clinic's market); empty for an uncontrolled item. */
    Optional<String> registerTypeOf(UUID t, UUID itemId) {
        return jdbc.query("SELECT r.register_type FROM pharmacy_item_profiles p JOIN tenants tn ON tn.id = p.tenant_id " +
                        "JOIN pharmacy_schedule_rules r ON r.schedule_class = p.schedule_class AND r.market = trim(tn.region_code) " +
                        "WHERE p.tenant_id = ? AND p.item_id = ? AND r.register_type IS NOT NULL",
                (rs, n) -> rs.getString(1), t, itemId).stream().findFirst();
    }

    /** PHL-038: the register type of the item sold under a price-list code (empty for an uncontrolled item or an unknown code). */
    Optional<String> registerTypeOfCode(UUID t, String chargeCode) {
        return jdbc.query("SELECT r.register_type FROM charge_catalogue c JOIN pharmacy_item_profiles p ON p.tenant_id = c.tenant_id AND p.item_id = c.id " +
                        "JOIN tenants tn ON tn.id = c.tenant_id JOIN pharmacy_schedule_rules r ON r.schedule_class = p.schedule_class AND r.market = trim(tn.region_code) " +
                        "WHERE c.tenant_id = ? AND c.code = ? AND r.register_type IS NOT NULL",
                (rs, n) -> rs.getString(1), t, chargeCode).stream().findFirst();
    }

    /** name and address of a patient, for the register row (the row stores them encrypted). */
    Optional<String[]> patient(UUID t, UUID patientId) {
        if (patientId == null) {
            return Optional.empty();
        }
        return jdbc.query("SELECT name, address FROM patients WHERE tenant_id = ? AND id = ?",
                (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, t, patientId).stream().findFirst();
    }

    /** Next number of the register; the counter row is locked by this statement until the transaction ends, so numbers are gapless. */
    long nextSeq(UUID t, String registerType) {
        return jdbc.queryForObject("INSERT INTO controlled_register_counters (tenant_id, register_type, last_seq) VALUES (?, ?, 1) " +
                "ON CONFLICT (tenant_id, register_type) DO UPDATE SET last_seq = controlled_register_counters.last_seq + 1 RETURNING last_seq",
                Long.class, t, registerType);
    }

    void insert(UUID id, UUID t, String registerType, long seq, String kind, UUID itemId, UUID batchId, int qty, Integer balance, UUID movementId,
                UUID invoiceId, byte[] nameEnc, byte[] addressEnc, String prescriberName, String prescriberRegNo, String rxRef, UUID recordedBy,
                java.time.Instant recordedAt, LocalDate entryDate, UUID corrects, String correctionField, String correctionReason, LocalDate retainUntil, java.time.Instant occurredAt, boolean recordedLate,
                UUID witnessId, Integer qtyDelta, String movementReason, String prevHash, String rowHash) {
        jdbc.update("INSERT INTO controlled_register_entries (id, tenant_id, register_type, seq, entry_kind, item_id, batch_id, qty, running_balance, " +
                        "movement_id, invoice_id, patient_name_enc, patient_address_enc, prescriber_name, prescriber_reg_no, rx_ref, recorded_by, recorded_at, " +
                        "entry_date, corrects_entry_id, correction_field, correction_reason, retain_until, occurred_at, recorded_late, " +
                        "witness_staff_id, qty_delta, movement_reason, prev_hash, row_hash) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id, t, registerType, seq, kind, itemId, batchId, qty, balance, movementId, invoiceId, nameEnc, addressEnc, prescriberName, prescriberRegNo,
                rxRef, recordedBy, java.sql.Timestamp.from(recordedAt), Date.valueOf(entryDate), corrects, correctionField, correctionReason, Date.valueOf(retainUntil),
                occurredAt == null ? null : java.sql.Timestamp.from(occurredAt), recordedLate, witnessId, qtyDelta, movementReason, prevHash, rowHash);
    }

    /** The register's own latest balance of a batch (corrections carry it forward); empty when the batch has no row with a balance yet. Call after {@link #nextSeq}: that lock serialises writers. */
    Optional<Integer> lastBalance(UUID t, String registerType, UUID itemId, UUID batchId) {
        return jdbc.query("SELECT running_balance FROM controlled_register_entries WHERE tenant_id = ? AND register_type = ? AND item_id = ? AND batch_id = ? " +
                "AND running_balance IS NOT NULL ORDER BY seq DESC LIMIT 1", (rs, n) -> rs.getInt(1), t, registerType, itemId, batchId).stream().findFirst();
    }

    /** Hash of the newest hashed row of the register; empty before the first one. */
    Optional<String> lastHash(UUID t, String registerType) {
        return jdbc.query("SELECT row_hash FROM controlled_register_entries WHERE tenant_id = ? AND register_type = ? AND row_hash IS NOT NULL ORDER BY seq DESC LIMIT 1",
                (rs, n) -> rs.getString(1), t, registerType).stream().findFirst();
    }

    /** One hashed row, as needed to recompute its hash. */
    record Link(long seq, String entryKind, UUID itemId, UUID batchId, int qty, Integer qtyDelta, Integer runningBalance, UUID witnessId, UUID recordedBy,
                java.time.Instant recordedAt, LocalDate entryDate, UUID correctsId, String prevHash, String rowHash) {
    }

    List<Link> chain(UUID t, String registerType) {
        return jdbc.query("SELECT seq, entry_kind, item_id, batch_id, qty, qty_delta, running_balance, witness_staff_id, recorded_by, recorded_at, entry_date, " +
                        "corrects_entry_id, prev_hash, row_hash FROM controlled_register_entries WHERE tenant_id = ? AND register_type = ? AND row_hash IS NOT NULL ORDER BY seq",
                (rs, n) -> new Link(rs.getLong("seq"), rs.getString("entry_kind"), rs.getObject("item_id", UUID.class), rs.getObject("batch_id", UUID.class),
                        rs.getInt("qty"), rs.getObject("qty_delta", Integer.class), rs.getObject("running_balance", Integer.class),
                        rs.getObject("witness_staff_id", UUID.class), rs.getObject("recorded_by", UUID.class), rs.getTimestamp("recorded_at").toInstant(),
                        rs.getDate("entry_date").toLocalDate(), rs.getObject("corrects_entry_id", UUID.class), rs.getString("prev_hash"), rs.getString("row_hash")),
                t, registerType);
    }

    /** A batch whose register balance (its newest row) is compared with the batch's on hand. */
    record Balance(String registerType, UUID itemId, String itemName, UUID batchId, String batchNo, int registerBalance, int onHand, UUID flagId) {
    }

    /** Newest register balance per (item, batch) with the batch's on-hand and the id of its open flag, if any. Batches never entered in the register are not listed. */
    List<Balance> balances(UUID t, String registerType) {
        return jdbc.query("SELECT l.register_type, l.item_id, c.name AS item_name, l.batch_id, b.batch_no, l.running_balance, b.qty_on_hand, " +
                        "(SELECT f.id FROM controlled_register_flags f WHERE f.tenant_id = l.tenant_id AND f.register_type = l.register_type AND f.item_id = l.item_id " +
                        "AND f.batch_id = l.batch_id AND f.resolved_at IS NULL) AS flag_id " +
                        "FROM (SELECT DISTINCT ON (item_id, batch_id) tenant_id, register_type, item_id, batch_id, running_balance FROM controlled_register_entries " +
                        "WHERE tenant_id = ? AND register_type = ? AND batch_id IS NOT NULL AND running_balance IS NOT NULL ORDER BY item_id, batch_id, seq DESC) l " +
                        "JOIN stock_batches b ON b.id = l.batch_id AND b.tenant_id = l.tenant_id JOIN charge_catalogue c ON c.id = l.item_id ORDER BY c.name, b.batch_no",
                (rs, n) -> new Balance(rs.getString("register_type"), rs.getObject("item_id", UUID.class), rs.getString("item_name"), rs.getObject("batch_id", UUID.class),
                        rs.getString("batch_no"), rs.getInt("running_balance"), rs.getInt("qty_on_hand"), rs.getObject("flag_id", UUID.class)), t, registerType);
    }

    /** Opens a flag unless the batch already has an open one; true when a new flag was raised. */
    boolean openFlag(UUID id, UUID t, String registerType, UUID itemId, UUID batchId, int registerBalance, int onHand, java.time.Instant now) {
        return jdbc.update("INSERT INTO controlled_register_flags (id, tenant_id, register_type, item_id, batch_id, register_balance, on_hand, raised_at) VALUES (?,?,?,?,?,?,?,?) " +
                "ON CONFLICT (tenant_id, register_type, item_id, batch_id) WHERE resolved_at IS NULL DO NOTHING", id, t, registerType, itemId, batchId, registerBalance, onHand,
                java.sql.Timestamp.from(now)) == 1;
    }

    /** The open flag with its batch's current register balance and on-hand, locked; empty when unknown, resolved or of another register. */
    Optional<int[]> lockOpenFlag(UUID t, String registerType, UUID flagId) {
        return jdbc.query("SELECT f.id, COALESCE((SELECT e.running_balance FROM controlled_register_entries e WHERE e.tenant_id = f.tenant_id AND e.register_type = f.register_type " +
                        "AND e.item_id = f.item_id AND e.batch_id = f.batch_id AND e.running_balance IS NOT NULL ORDER BY e.seq DESC LIMIT 1), 0) AS reg, b.qty_on_hand " +
                        "FROM controlled_register_flags f JOIN stock_batches b ON b.id = f.batch_id AND b.tenant_id = f.tenant_id " +
                        "WHERE f.tenant_id = ? AND f.register_type = ? AND f.id = ? AND f.resolved_at IS NULL FOR UPDATE OF f",
                (rs, n) -> new int[]{rs.getInt("reg"), rs.getInt("qty_on_hand")}, t, registerType, flagId).stream().findFirst();
    }

    void resolveFlag(UUID t, UUID flagId, UUID by, String note, java.time.Instant now) {
        jdbc.update("UPDATE controlled_register_flags SET resolved_at = ?, resolved_by = ?, resolution_note = ? WHERE tenant_id = ? AND id = ?",
                java.sql.Timestamp.from(now), by, note, t, flagId);
    }

    Optional<Stored> find(UUID t, String registerType, UUID id) {
        return jdbc.query("SELECT id, register_type, item_id, batch_id, qty, running_balance, patient_name_enc, patient_address_enc, prescriber_name, " +
                        "prescriber_reg_no, rx_ref, movement_id FROM controlled_register_entries WHERE tenant_id = ? AND register_type = ? AND id = ?",
                (rs, n) -> new Stored(rs.getObject("id", UUID.class), rs.getString("register_type"), rs.getObject("item_id", UUID.class),
                        rs.getObject("batch_id", UUID.class), rs.getInt("qty"), rs.getObject("running_balance", Integer.class),
                        rs.getBytes("patient_name_enc"), rs.getBytes("patient_address_enc"), rs.getString("prescriber_name"),
                        rs.getString("prescriber_reg_no"), rs.getString("rx_ref"), rs.getObject("movement_id", UUID.class)), t, registerType, id).stream().findFirst();
    }

    /** The newest correction of an entry, so a second correction builds on the first instead of the original (PHL-022-D1). */
    Optional<Stored> latestCorrection(UUID t, String registerType, UUID id) {
        return jdbc.query("SELECT id FROM controlled_register_entries WHERE tenant_id = ? AND register_type = ? AND corrects_entry_id = ? " +
                "AND entry_kind = 'correction' ORDER BY seq DESC LIMIT 1", (rs, n) -> rs.getObject(1, UUID.class), t, registerType, id)
                .stream().findFirst().flatMap(c -> find(t, registerType, c));
    }

    /** Issue rows of an invoice that no void row refers to yet. */
    List<Stored> unvoidedIssues(UUID t, UUID invoiceId) {
        return jdbc.query("SELECT e.id FROM controlled_register_entries e WHERE e.tenant_id = ? AND e.invoice_id = ? AND e.entry_kind = 'issue' " +
                "AND NOT EXISTS (SELECT 1 FROM controlled_register_entries v WHERE v.tenant_id = e.tenant_id AND v.corrects_entry_id = e.id AND v.entry_kind = 'void') " +
                "ORDER BY e.seq", (rs, n) -> rs.getObject(1, UUID.class), t, invoiceId)
                .stream().flatMap(i -> find(t, "IN_H1", i).stream()).toList();
    }

    /** Statutory order (seq) within [from, to] by entry date, after {@code afterSeq}; callers decrypt the patient columns. */
    List<Row> page(UUID t, String registerType, LocalDate from, LocalDate to, long afterSeq, int limit) {
        return jdbc.query(SELECT_ROW + "WHERE e.tenant_id = ? AND e.register_type = ? AND e.entry_date BETWEEN ? AND ? AND e.seq > ? ORDER BY e.seq LIMIT ?",
                ROW, t, registerType, Date.valueOf(from), Date.valueOf(to), afterSeq, limit);
    }

    long count(UUID t, String registerType, LocalDate from, LocalDate to) {
        return jdbc.queryForObject("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ? AND register_type = ? AND entry_date BETWEEN ? AND ?",
                Long.class, t, registerType, Date.valueOf(from), Date.valueOf(to));
    }

    /** Deletes entries whose retain_until is before today and that no still-retained row refers to; returns the number per register type. The flag is transaction-local. */
    java.util.Map<String, Integer> purgeExpired(UUID t, LocalDate today) {
        jdbc.queryForObject("SELECT set_config('app.register_purge', 'on', true)", String.class);
        java.util.Map<String, Integer> out = new java.util.TreeMap<>();
        jdbc.query("DELETE FROM controlled_register_entries e WHERE e.tenant_id = ? AND e.retain_until < ? AND NOT EXISTS (SELECT 1 FROM controlled_register_entries k " +
                        "WHERE k.tenant_id = e.tenant_id AND k.corrects_entry_id = e.id AND k.retain_until >= ?) RETURNING e.register_type",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.merge(rs.getString(1), 1, Integer::sum), t, Date.valueOf(today), Date.valueOf(today));
        jdbc.queryForObject("SELECT set_config('app.register_purge', 'off', true)", String.class);
        return out;
    }

    private static final String SELECT_ROW = "SELECT e.*, c.name AS item_name, b.batch_no, (SELECT k.seq FROM controlled_register_entries k WHERE k.id = e.corrects_entry_id) AS corrects_seq " +
            "FROM controlled_register_entries e JOIN charge_catalogue c ON c.id = e.item_id LEFT JOIN stock_batches b ON b.id = e.batch_id ";

    private static final RowMapper<Row> ROW = (rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getLong("seq"), rs.getString("register_type"), rs.getString("entry_kind"),
                rs.getObject("item_id", UUID.class), rs.getString("item_name"), rs.getObject("batch_id", UUID.class), rs.getString("batch_no"), rs.getInt("qty"),
                rs.getObject("running_balance", Integer.class), rs.getBytes("patient_name_enc"), rs.getBytes("patient_address_enc"),
                rs.getString("prescriber_name"), rs.getString("prescriber_reg_no"), rs.getString("rx_ref"), rs.getObject("recorded_by", UUID.class),
                rs.getTimestamp("recorded_at").toInstant(), rs.getDate("entry_date").toLocalDate(), rs.getObject("corrects_entry_id", UUID.class),
                rs.getString("correction_field"), rs.getString("correction_reason"), rs.getDate("retain_until").toLocalDate(), rs.getObject("corrects_seq", Long.class),
                rs.getTimestamp("occurred_at") == null ? null : rs.getTimestamp("occurred_at").toInstant(), rs.getBoolean("recorded_late"),
                rs.getObject("witness_staff_id", UUID.class), rs.getObject("qty_delta", Integer.class), rs.getString("movement_reason"));

    Optional<Row> one(UUID t, String registerType, UUID id) {
        return jdbc.query(SELECT_ROW + "WHERE e.tenant_id = ? AND e.register_type = ? AND e.id = ?", ROW, t, registerType, id).stream().findFirst();
    }

    /** A row as stored: patient name and address are still ciphertext. */
    record Row(UUID id, long seq, String registerType, String entryKind, UUID itemId, String itemName, UUID batchId, String batchNo, int qty,
               Integer runningBalance, byte[] nameEnc, byte[] addressEnc, String prescriberName, String prescriberRegNo, String rxRef, UUID recordedBy,
               java.time.Instant recordedAt, LocalDate entryDate, UUID correctsEntryId, String correctionField, String correctionReason,
               LocalDate retainUntil, Long correctsSeq, java.time.Instant occurredAt, boolean recordedLate, UUID witnessId, Integer qtyDelta, String movementReason) {
        RegisterDtos.Entry toEntry(String name, String address) {
            return new RegisterDtos.Entry(id, seq, registerType, entryKind, itemId, itemName, batchId, batchNo, qty, runningBalance, name, address,
                    prescriberName, prescriberRegNo, rxRef, recordedBy, recordedAt, entryDate, correctsEntryId, correctsSeq, correctionField, correctionReason, retainUntil, occurredAt, recordedLate, witnessId, qtyDelta, movementReason);
        }
    }
}

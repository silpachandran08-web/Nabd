package com.nabd.hms.billing;

import com.nabd.hms.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.billing.CheckoutModels.ChargeRow;
import static com.nabd.hms.billing.CheckoutModels.InvoiceRow;
import static com.nabd.hms.billing.CheckoutModels.LineItemInput;
import static com.nabd.hms.billing.CheckoutModels.PharmacyChargeRow;
import static com.nabd.hms.billing.CheckoutModels.LineItemRow;
import static com.nabd.hms.billing.CheckoutModels.PaymentRow;
import static com.nabd.hms.billing.CheckoutModels.PrescribedItemRow;
import static com.nabd.hms.billing.CheckoutModels.QueueEntryContext;
import static com.nabd.hms.billing.CheckoutModels.VoidableInvoice;

@Repository
class CheckoutRepository {

    private final JdbcTemplate jdbc;
    private final com.nabd.hms.pharmacy.api.StockCommands stock;
    private final com.nabd.hms.pharmacy.api.RxDispensing dispensing;
    private final com.nabd.hms.queue.api.VisitQueries visits; // PLT-035: visit facts come from the visit module, never queue_entries SQL
    private final com.nabd.hms.nursing.api.ProcedureBilling procedures; // PLT-036: procedure_orders is written by nursing only

    CheckoutRepository(JdbcTemplate jdbc, com.nabd.hms.pharmacy.api.StockCommands stock, com.nabd.hms.pharmacy.api.RxDispensing dispensing,
                       com.nabd.hms.queue.api.VisitQueries visits, com.nabd.hms.nursing.api.ProcedureBilling procedures) {
        this.procedures = procedures;
        this.dispensing = dispensing;
        this.visits = visits;
        this.jdbc = jdbc;
        this.stock = stock;
    }

    Optional<String> findTenantRegion(UUID tenantId) {
        return jdbc.query("SELECT region_code FROM tenants WHERE id = ?", (rs, i) -> rs.getString("region_code"), tenantId)
                .stream().findFirst();
    }

    // Pharmacy items (E16, Hybrid mode) are charge_catalogue rows with a non-null stock_qty — hidden
    // from Fast Checkout entirely unless the tenant's pharmacy mode is 'hybrid', matching the
    // wireframe's "in External mode every inventory and dispensing screen is genuinely absent" rule.
    List<ChargeRow> listActiveCharges(UUID tenantId) {
        return jdbc.query(
                "SELECT c.id, c.code, c.name, c.category, c.base_amount, c.follow_up_amount, c.tax_rate_percent, c.stock_qty, " +
                        "COALESCE(c.is_rx, false) AS is_rx " +
                        "FROM charge_catalogue c LEFT JOIN pharmacy_settings ps ON ps.tenant_id = c.tenant_id " +
                        "LEFT JOIN pharmacy_item_profiles pp ON pp.item_id = c.id AND pp.tenant_id = c.tenant_id " +
                        // PHL-004: stocked items are offered in Hybrid / In-house, and never when flagged 'buy outside'
                        "WHERE c.tenant_id = ? AND c.active = true AND (c.stock_qty IS NULL OR (ps.mode IN ('hybrid', 'in_house') AND COALESCE(pp.in_house, true))) " +
                        "ORDER BY c.display_order, c.name",
                (rs, i) -> new ChargeRow(UUID.fromString(rs.getString("id")), rs.getString("code"), rs.getString("name"),
                        rs.getString("category"), rs.getBigDecimal("base_amount"), rs.getBigDecimal("follow_up_amount"),
                        rs.getBigDecimal("tax_rate_percent"), (Integer) rs.getObject("stock_qty"), rs.getBoolean("is_rx")),
                tenantId);
    }

    /** NB-146: a completed-but-unbilled procedure the nurse finished during this visit — surfaced so
     * Fast Checkout can pre-load it, the same narrow-direct-query precedent as pharmacy stock (V25). */
    List<ChargeRow> listPendingProcedures(UUID tenantId, UUID queueEntryId) {
        return jdbc.query(
                "SELECT id, charge_code, charge_name, base_amount, tax_rate_percent FROM procedure_orders " +
                        "WHERE tenant_id = ? AND queue_entry_id = ? AND status = 'completed' AND billed = false",
                (rs, i) -> new ChargeRow(UUID.fromString(rs.getString("id")), rs.getString("charge_code"),
                        rs.getString("charge_name"), "Procedure", rs.getBigDecimal("base_amount"), null,
                        rs.getBigDecimal("tax_rate_percent"), null, false),
                tenantId, queueEntryId);
    }

    /** NB-179: the signed Rx for this visit, so whoever's billing can see what to dispense —
     * no separate dispense screen, same "visible from billing" precedent as pharmacy stock (V25). */
    List<PrescribedItemRow> findSignedPrescriptionItems(UUID tenantId, UUID queueEntryId) {
        return jdbc.query(
                "SELECT pi.id, pi.drug_name, pi.dosage, pi.frequency, pi.duration, pi.instructions, pi.quantity, " +
                        "(SELECT COALESCE(SUM(li.quantity), 0) FROM invoice_line_items li JOIN invoices i ON i.id = li.invoice_id " +
                        "  WHERE li.tenant_id = pi.tenant_id AND li.prescription_item_id = pi.id AND i.status <> 'void') AS dispensed " +
                        "FROM prescription_items pi JOIN prescriptions pr ON pr.id = pi.prescription_id " +
                        "WHERE pr.tenant_id = ? AND pr.queue_entry_id = ? AND pr.status = 'signed' ORDER BY pi.display_order",
                (rs, i) -> new PrescribedItemRow(UUID.fromString(rs.getString("id")), rs.getString("drug_name"), rs.getString("dosage"),
                        rs.getString("frequency"), rs.getString("duration"), rs.getString("instructions"),
                        rs.getBigDecimal("quantity"), rs.getBigDecimal("dispensed")),
                tenantId, queueEntryId);
    }

    void markProceduresBilled(UUID tenantId, UUID queueEntryId) {
        procedures.markVisitBilled(tenantId, queueEntryId);
    }

    /** PHL-043: the price-list heads another module (lab orders) put on this visit's bill through billing.api.VisitCharges, not billed yet. */
    List<UUID> pendingChargeItemIds(UUID tenantId, UUID queueEntryId) {
        return jdbc.queryForList("SELECT charge_item_id FROM visit_pending_charges WHERE tenant_id = ? AND queue_entry_id = ? AND status = 'pending'",
                UUID.class, tenantId, queueEntryId);
    }

    /** PHL-043: the pending charges this checkout billed. One the desk took off the bill stays pending for the visit's next billing stop. */
    void markPendingChargesBilled(UUID tenantId, UUID queueEntryId, UUID invoiceId, List<UUID> billedChargeItemIds) {
        jdbc.update("UPDATE visit_pending_charges SET status = 'billed', invoice_id = ?, settled_at = now() "
                        + "WHERE tenant_id = ? AND queue_entry_id = ? AND status = 'pending' AND charge_item_id = ANY (?)",
                invoiceId, tenantId, queueEntryId, billedChargeItemIds.stream().filter(java.util.Objects::nonNull).toArray(UUID[]::new));
    }

    /** PLT-035: through queue.api.VisitQueries (billing SQL never touches queue_entries). */
    Optional<QueueEntryContext> findQueueEntryContext(UUID tenantId, UUID queueEntryId) {
        return visits.visit(tenantId, queueEntryId)
                .map(v -> new QueueEntryContext(v.patientId(), v.doctorId(), v.departmentId(), v.status(), v.hasAppointment()));
    }

    Optional<String> findPatientName(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT name FROM patients WHERE tenant_id = ? AND id = ?",
                (rs, i) -> rs.getString("name"), tenantId, patientId).stream().findFirst();
    }

    Optional<String> findStaffName(UUID tenantId, UUID staffId) {
        return jdbc.query("SELECT name FROM staff WHERE tenant_id = ? AND id = ?",
                (rs, i) -> rs.getString("name"), tenantId, staffId).stream().findFirst();
    }

    /** FIN-015: date of the last completed visit with this doctor billed at full price; a follow-up visit does not restart the window.
     * PLT-035: the completed visits come from VisitQueries; billing only checks its own invoices for a follow_up line. */
    LocalDate lastFullPriceVisit(UUID tenantId, UUID patientId, UUID doctorId) {
        List<com.nabd.hms.queue.api.VisitQueries.VisitDay> done = visits.completedVisits(tenantId, patientId, doctorId);
        if (done.isEmpty()) return null;
        java.util.Set<UUID> followUps = new java.util.HashSet<>(jdbc.queryForList(
                "SELECT DISTINCT i.queue_entry_id FROM invoices i JOIN invoice_line_items li ON li.invoice_id = i.id " +
                        "WHERE i.tenant_id = ? AND i.queue_entry_id = ANY(?::uuid[]) AND li.tier = 'follow_up'",
                UUID.class, tenantId, uuidArray(done.stream().map(com.nabd.hms.queue.api.VisitQueries.VisitDay::visitId).toList())));
        return done.stream().filter(v -> !followUps.contains(v.visitId())).map(com.nabd.hms.queue.api.VisitQueries.VisitDay::date)
                .findFirst().orElse(null); // newest first
    }

    /** FIN-016: the check-in's urgent flag (queue_entries.priority, owned by the visit module; read through VisitQueries). */
    boolean isUrgent(UUID tenantId, UUID queueEntryId) {
        return visits.visit(tenantId, queueEntryId).map(com.nabd.hms.queue.api.VisitQueries.Visit::urgent).orElse(false);
    }

    /** A Postgres uuid[] literal for {@code = ANY(?::uuid[])} (ScheduleRepository.flagNeedsReschedule does the same). */
    static String uuidArray(List<UUID> ids) {
        return "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}";
    }

    /** FIN-015: a doctor's own fee for a consultation head, or null (blank override: the base amount applies). */
    BigDecimal findDoctorFee(UUID tenantId, UUID chargeId, UUID doctorId) {
        return jdbc.query("SELECT amount FROM charge_doctor_fees WHERE tenant_id = ? AND charge_id = ? AND doctor_id = ?",
                (rs, i) -> rs.getBigDecimal(1), tenantId, chargeId, doctorId).stream().findFirst().orElse(null);
    }

    /** FIN-006: the number comes from the facility's gapless series (allocated in this transaction); currency and *_minor are filled by the DB. */
    UUID insertInvoice(UUID tenantId, UUID queueEntryId, UUID patientId, UUID doctorId, BigDecimal subtotal,
                        BigDecimal discount, BigDecimal tax, BigDecimal roundOff, BigDecimal total, UUID createdBy,
                        com.nabd.hms.organization.api.SeriesAllocator.Allocation number) {
        return jdbc.queryForObject(
                "INSERT INTO invoices (tenant_id, queue_entry_id, patient_id, doctor_id, subtotal, discount, tax, round_off, total, created_by, " +
                        "invoice_number, invoice_series_id, series_number) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, queueEntryId, patientId, doctorId, subtotal, discount, tax, roundOff, total, createdBy,
                number.formatted(), number.seriesId(), number.number());
    }

    /** PHL-036: what makes an invoice an offline bill (the sale time is the GST date, not the sync time). */
    void stampOffline(UUID tenantId, UUID invoiceId, String provisionalNo, java.time.Instant soldAt, String deviceId) {
        jdbc.update("UPDATE invoices SET provisional_no = ?, created_offline_at = ?, device_id = ? WHERE tenant_id = ? AND id = ?",
                provisionalNo, java.sql.Timestamp.from(soldAt), deviceId, tenantId, invoiceId);
    }

    BigDecimal invoiceTotal(UUID tenantId, UUID invoiceId) {
        return jdbc.queryForObject("SELECT total FROM invoices WHERE tenant_id = ? AND id = ?", BigDecimal.class, tenantId, invoiceId);
    }

    /** PHL-038: a 'UPI - verify later' claim from an offline bill; not a payment (invoice_payments is untouched), so it is never counted as collected. */
    void insertPendingPayment(UUID tenantId, UUID invoiceId, BigDecimal amount, String externalRef, UUID recordedBy) {
        jdbc.update("INSERT INTO invoice_pending_payments (tenant_id, invoice_id, amount, external_ref, recorded_by) VALUES (?,?,?,?,?)",
                tenantId, invoiceId, amount, externalRef, recordedBy);
    }

    void insertLineItems(UUID tenantId, UUID invoiceId, List<LineItemInput> items, UUID staffId) {
        appendLineItems(tenantId, invoiceId, items, 0, staffId);
    }

    /** NB-355: a department whose flow bills mid-visit (e.g. a consultation fee at an interim
     * billing_pending stop) keeps adding to the SAME invoice at each later billing checkpoint
     * rather than creating a new one — display_order continues from whatever's already there. */
    void appendLineItems(UUID tenantId, UUID invoiceId, List<LineItemInput> items, int startOrder, UUID staffId) {
        int order = startOrder;
        List<com.nabd.hms.pharmacy.api.RxDispensing.Line> dispensed = new java.util.ArrayList<>();
        for (LineItemInput item : items) {
            var issued = decrementPharmacyStockIfApplicable(invoiceId, item, dispensed);
            // PHL-037: an Rx item an offline bill sold without a valid link is stored unlinked and marked (the review conflict is raised by the sync)
            boolean unlinkedOffline = item.isRx() && com.nabd.hms.pharmacy.OfflineGateRelax.unlinked(item.chargeCode(), item.prescriptionItemId(), item.paperRxLineId());
            BigDecimal lineTotal = item.unitPrice().multiply(BigDecimal.valueOf(item.quantity()));
            jdbc.update(
                    "INSERT INTO invoice_line_items (tenant_id, invoice_id, charge_code, charge_name, category, " +
                            "quantity, unit_price, tax_rate_percent, line_total, display_order, charge_catalogue_id, list_unit_price, " +
                            "tier, override_reason_code, override_note, overridden_by, is_rx, prescription_item_id, schedule_class, batch_id, paper_rx_line_id, rx_unlinked_offline) " +
                            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    tenantId, invoiceId, item.chargeCode(), item.chargeName(), item.category(), item.quantity(),
                    item.unitPrice(), item.taxRatePercent(), lineTotal, order++, item.catalogueId(), item.listUnitPrice(),
                    item.tier(), item.overrideReasonCode(), item.overrideNote(), item.overriddenBy(), item.isRx(),
                    unlinkedOffline ? null : item.prescriptionItemId(),
                    issued == null ? null : issued.scheduleClass(), issued == null ? null : issued.batchId(), unlinkedOffline ? null : item.paperRxLineId(), unlinkedOffline);
        }
        dispensing.record(invoiceId, staffId, dispensed); // PHL-018: dispenses row + stock discrepancies
        dispensing.registerIssues(invoiceId, staffId); // PHL-022: Schedule H1 register, same transaction
    }

    int nextLineItemOrder(UUID tenantId, UUID invoiceId) {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(display_order), -1) FROM invoice_line_items WHERE tenant_id = ? AND invoice_id = ?",
                Integer.class, tenantId, invoiceId);
        return (max == null ? -1 : max) + 1;
    }

    /** Recomputes and overwrites an existing invoice's totals. FIN-003: {@code discount} is the SUM of the
     * invoice_discounts ledger (earlier checkpoints plus this one), never a replacement. */
    void updateInvoiceTotals(UUID tenantId, UUID invoiceId, BigDecimal subtotal, BigDecimal discount,
                              BigDecimal tax, BigDecimal roundOff, BigDecimal total, String status) {
        jdbc.update("UPDATE invoices SET subtotal = ?, discount = ?, tax = ?, round_off = ?, total = ?, status = ?, version = version + 1 " +
                        "WHERE tenant_id = ? AND id = ?",
                subtotal, discount, tax, roundOff, total, status, tenantId, invoiceId);
    }

    /** V3-004: the catalogue rows behind these codes, active or not, keyed by code; one batched query (PHL-001, DP-30). */
    java.util.Map<String, PharmacyChargeRow> findCatalogueCharges(UUID tenantId, List<String> chargeCodes) {
        java.util.Map<String, PharmacyChargeRow> out = new java.util.HashMap<>();
        jdbc.query(
                "SELECT code, id, name, category, base_amount, follow_up_amount, emergency_amount, tax_rate_percent, active, doctor_override, " +
                        "stock_qty IS NOT NULL AS stocked, COALESCE(is_rx, false) AS is_rx FROM charge_catalogue " +
                        "WHERE tenant_id = ? AND code = ANY (?)",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put(rs.getString("code"), new PharmacyChargeRow(
                        UUID.fromString(rs.getString("id")), rs.getString("name"), rs.getString("category"), rs.getBigDecimal("base_amount"),
                        rs.getBigDecimal("follow_up_amount"), rs.getBigDecimal("tax_rate_percent"), rs.getBoolean("active"),
                        rs.getBoolean("doctor_override"), rs.getBoolean("stocked"), rs.getBoolean("is_rx"), rs.getBigDecimal("emergency_amount"))),
                tenantId, chargeCodes.toArray(String[]::new));
        return out;
    }

    /** FIN-018: approvalId = the owner approval the rows were issued under (null below the threshold). */
    void insertDiscounts(UUID tenantId, UUID invoiceId, List<BillingPricing.DiscountInput> discounts, UUID staffId, UUID approvalId) {
        for (var d : discounts) {
            jdbc.update("INSERT INTO invoice_discounts (tenant_id, invoice_id, kind, value, amount, reason_code, note, applied_by, approval_id) " +
                    "VALUES (?,?,?,?,?,?,?,?,?)", tenantId, invoiceId, d.kind(), d.value(), d.amount(), d.reasonCode(), d.note(), staffId, approvalId);
        }
    }

    BigDecimal sumDiscounts(UUID tenantId, UUID invoiceId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM invoice_discounts WHERE tenant_id = ? AND invoice_id = ?",
                BigDecimal.class, tenantId, invoiceId);
    }

    Optional<String> findPharmacyMode(UUID tenantId) {
        return jdbc.query("SELECT mode FROM pharmacy_settings WHERE tenant_id = ?",
                (rs, i) -> rs.getString("mode"), tenantId).stream().findFirst();
    }

    /** Billing a stocked pharmacy item takes it off the shelf in the same transaction, through the pharmacy module's
     * StockCommands (PHL-003); an ordinary charge is untouched. Returns the item's schedule class as sold (PHL-002) and the batch
     * it came from (PHL-011), else null. */
    private com.nabd.hms.pharmacy.api.RxDispensing.Issued decrementPharmacyStockIfApplicable(UUID invoiceId, LineItemInput line, List<com.nabd.hms.pharmacy.api.RxDispensing.Line> dispensed) {
        return stock.stockedItem(line.chargeCode()).map(item -> {
            var issued = dispensing.issue(item, line.quantity(), invoiceId, line.shortfallReason()); // PHL-018: a reason lets a shortfall through
            if (line.prescriptionItemId() != null || issued.shortQty() > 0) {
                dispensed.add(new com.nabd.hms.pharmacy.api.RxDispensing.Line(line.chargeCode(), item, line.quantity(), issued.shortQty(),
                        line.shortfallReason(), line.prescriptionItemId()));
            }
            return issued;
        }).orElse(null);
    }

    /** PHA-011: locks the invoice row so two concurrent voids (or a void racing a payment) run one after the other. */
    Optional<VoidableInvoice> lockInvoiceForVoid(UUID tenantId, UUID invoiceId) {
        return jdbc.query("SELECT invoice_number, status, paid FROM invoices WHERE tenant_id = ? AND id = ? FOR UPDATE",
                (rs, i) -> new VoidableInvoice(rs.getString("invoice_number"), rs.getString("status"), rs.getBigDecimal("paid")),
                tenantId, invoiceId).stream().findFirst();
    }

    /** PHL-022: Schedule H1 register rows of a voided invoice. */
    void registerVoids(UUID invoiceId, UUID staffId, String reason) {
        dispensing.registerVoids(invoiceId, staffId, reason);
    }

    void markInvoiceVoid(UUID tenantId, UUID invoiceId, UUID staffId, String reason) {
        jdbc.update("UPDATE invoices SET status = 'void', voided_at = now(), voided_by = ?, void_reason = ? " +
                "WHERE tenant_id = ? AND id = ?", staffId, reason, tenantId, invoiceId);
    }

    /** PHA-011: puts every stocked line of the invoice back on the shelf, one immutable 'restock' movement per
     * line. Returns {code, quantity} pairs restored, for the audit detail. Caller holds the invoice lock and
     * the transaction, so the restock and the status change commit or roll back together. */
    List<Object[]> restockInvoiceLines(UUID tenantId, UUID invoiceId, UUID staffId, String reason) {
        List<Object[]> restored = new java.util.ArrayList<>();
        // Sum per code so a code billed on two lines (two checkpoints) restocks in one movement; ORDER BY keeps lock order stable.
        List<Object[]> lines = jdbc.query(
                "SELECT c.id, li.charge_code, SUM(li.quantity) AS qty FROM invoice_line_items li " +
                        "JOIN charge_catalogue c ON c.tenant_id = li.tenant_id AND c.code = li.charge_code AND c.stock_qty IS NOT NULL " +
                        "WHERE li.tenant_id = ? AND li.invoice_id = ? GROUP BY c.id, li.charge_code ORDER BY li.charge_code",
                (rs, i) -> new Object[]{UUID.fromString(rs.getString("id")), rs.getString("charge_code"), rs.getInt("qty")},
                tenantId, invoiceId);
        for (Object[] l : lines) {
            int qty = (Integer) l[2] - dispensing.shortfallOf(invoiceId, (UUID) l[0]); // PHL-018: units that never left the shelf
            if (qty <= 0) continue;
            stock.returnIn((UUID) l[0], qty, invoiceId, staffId, reason);
            restored.add(new Object[]{l[1], qty});
        }
        return restored;
    }

    /** OPS-006: empty = no such invoice in this clinic; a null element = untouched since V2603 (reads as 0). */
    java.util.List<Long> changeSeq(UUID tenantId, UUID invoiceId) {
        return jdbc.query("SELECT change_seq FROM invoices WHERE tenant_id = ? AND id = ?", (rs, i) -> rs.getObject(1, Long.class), tenantId, invoiceId);
    }

    Optional<InvoiceRow> findInvoice(UUID tenantId, UUID invoiceId) {
        return jdbc.query(INVOICE_SELECT + "WHERE tenant_id = ? AND id = ?", invoiceMapper(), tenantId, invoiceId)
                .stream().findFirst();
    }

    Optional<InvoiceRow> findInvoiceByQueueEntry(UUID tenantId, UUID queueEntryId) {
        return jdbc.query(INVOICE_SELECT + "WHERE tenant_id = ? AND queue_entry_id = ?", invoiceMapper(), tenantId, queueEntryId)
                .stream().findFirst();
    }

    List<LineItemRow> findLineItems(UUID tenantId, UUID invoiceId) {
        return jdbc.query(
                "SELECT id, charge_code, charge_name, category, quantity, unit_price, tax_rate_percent, line_total, " +
                        "list_unit_price, tier, override_reason_code, tax_category, tax_inclusive, inter_state, sac_hsn, taxable_minor FROM invoice_line_items WHERE tenant_id = ? AND invoice_id = ? ORDER BY display_order",
                (rs, i) -> new LineItemRow(rs.getString("charge_code"), rs.getString("charge_name"), rs.getString("category"),
                        rs.getInt("quantity"), rs.getBigDecimal("unit_price"), rs.getBigDecimal("tax_rate_percent"),
                        rs.getBigDecimal("line_total"), rs.getBigDecimal("list_unit_price"), rs.getString("tier"),
                        rs.getString("override_reason_code"), rs.getObject("id", UUID.class), rs.getString("tax_category"),
                        rs.getBoolean("tax_inclusive"), rs.getBoolean("inter_state"), rs.getString("sac_hsn"),
                        (Long) rs.getObject("taxable_minor")),
                tenantId, invoiceId);
    }

    List<PaymentRow> findPayments(UUID tenantId, UUID invoiceId) {
        return jdbc.query(
                "SELECT id, method, amount, recorded_at, idempotency_key FROM invoice_payments WHERE tenant_id = ? AND invoice_id = ? ORDER BY recorded_at",
                (rs, i) -> new PaymentRow(UUID.fromString(rs.getString("id")), rs.getString("method"),
                        rs.getBigDecimal("amount"), rs.getTimestamp("recorded_at").toInstant(), rs.getString("idempotency_key")),
                tenantId, invoiceId);
    }

    /** FIN-001: the invoice row lock that serialises payments, totals changes and voids on one invoice. */
    Optional<InvoiceRow> lockInvoice(UUID tenantId, UUID invoiceId) {
        return jdbc.query(INVOICE_SELECT + "WHERE tenant_id = ? AND id = ? FOR UPDATE", invoiceMapper(), tenantId, invoiceId)
                .stream().findFirst();
    }

    /** The invoice a payment with this Idempotency-Key was already recorded on, if any. */
    Optional<UUID> findInvoiceByPaymentKey(UUID tenantId, String key) {
        return jdbc.query("SELECT invoice_id FROM invoice_payments WHERE tenant_id = ? AND idempotency_key = ?",
                (rs, i) -> UUID.fromString(rs.getString("invoice_id")), tenantId, key).stream().findFirst();
    }

    /** recorded_at is the wall clock, not the transaction start: the payments of one split sale (one transaction) list in the order they were taken. */
    UUID insertPayment(UUID tenantId, UUID invoiceId, String method, BigDecimal amount, UUID recordedBy,
                       String reference, String idempotencyKey, String receiptNumber) {
        return jdbc.queryForObject("INSERT INTO invoice_payments (tenant_id, invoice_id, method, amount, recorded_by, reference, idempotency_key, receipt_number, recorded_at) " +
                "VALUES (?,?,?,?,?,?,?,?, clock_timestamp()) RETURNING id", UUID.class,
                tenantId, invoiceId, method, amount, recordedBy, reference, idempotencyKey, receiptNumber);
    }

    /** paid is always the sum of the payment rows, never an absolute value computed in Java. */
    void syncInvoicePaid(UUID tenantId, UUID invoiceId, String status) {
        jdbc.update("UPDATE invoices SET paid = (SELECT COALESCE(SUM(amount), 0) FROM invoice_payments WHERE tenant_id = ? AND invoice_id = ?), " +
                        "status = ?, version = version + 1 WHERE tenant_id = ? AND id = ?",
                tenantId, invoiceId, status, tenantId, invoiceId);
    }

    BigDecimal sumPayments(UUID tenantId, UUID invoiceId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM invoice_payments WHERE tenant_id = ? AND invoice_id = ?",
                BigDecimal.class, tenantId, invoiceId);
    }

    private static final String INVOICE_SELECT =
            "SELECT id, invoice_number, queue_entry_id, patient_id, doctor_id, subtotal, discount, tax, round_off, " +
                    "total, paid, status, created_at, payer_share FROM invoices ";

    private RowMapper<InvoiceRow> invoiceMapper() {
        return (rs, i) -> new InvoiceRow(
                UUID.fromString(rs.getString("id")), rs.getString("invoice_number"),
                uuidOrNull(rs, "queue_entry_id"), uuidOrNull(rs, "patient_id"),
                uuidOrNull(rs, "doctor_id"), rs.getBigDecimal("subtotal"), rs.getBigDecimal("discount"),
                rs.getBigDecimal("tax"), rs.getBigDecimal("round_off"), rs.getBigDecimal("total"), rs.getBigDecimal("paid"),
                rs.getString("status"), rs.getTimestamp("created_at").toInstant(), rs.getBigDecimal("payer_share"));
    }

    /** NB-186: OTC sale invoices leave queue_entry_id/patient_id/doctor_id null. */
    private static UUID uuidOrNull(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        String s = rs.getString(column);
        return s == null ? null : UUID.fromString(s);
    }
}

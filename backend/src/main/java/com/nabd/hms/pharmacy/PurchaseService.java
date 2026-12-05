package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EmailSender;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.organization.dpa.SimplePdf;
import com.nabd.hms.pharmacy.dto.PurchaseDtos;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * PHL-025: suppliers, reorder suggestions from the 30-day sales rollup and one draft purchase order per supplier.
 * PHL-026: numbering, maker-checker approval, sending a document link, goods-receipt tracking. On-order = ordered minus received on every
 * draft, approved, sent and partially received PO line (cancelled and received POs drop out).
 * shortcut: the PO PDF is Latin-1 (SimplePdf), so non-Latin item names print as '?'; upgrade when SimplePdf gets an Arabic-capable font.
 */
@Service
public class PurchaseService {

    static final int WINDOW_DAYS = 30;
    private static final Logger log = LoggerFactory.getLogger(PurchaseService.class);
    /** The supplier's document link works this long after sending. */
    static final Duration LINK_TTL = Duration.ofDays(30);

    private final PurchaseRepository repo;
    private final TenantContext tenant;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final NotificationPort notifications;
    private final EmailSender email;
    private final EventPublisher events;
    private final String apiBase;

    PurchaseService(PurchaseRepository repo, TenantContext tenant, ClinicClock clock, AuditService audit, ActorDirectory actors,
                    NotificationPort notifications, EmailSender email, EventPublisher events,
                    @Value("${app.api-base-url:http://localhost:8080}") String apiBase) {
        this.notifications = notifications;
        this.email = email;
        this.events = events;
        this.apiBase = apiBase.replaceAll("/+$", "");
        this.repo = repo;
        this.tenant = tenant;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
    }

    /**
     * max(0, reorder + velocity x leadTime - onHand - onOrder) with velocity = sold30 / 30, rounded up to whole units and then
     * up to the supplier pack. Integer math on 30 x the formula, so 3/day x 2 days is exactly 6, never 5.999.
     */
    static int suggestedQty(int reorderLevel, int sold30, int leadTimeDays, int onHand, int onOrder, int packSize) {
        long num = (long) reorderLevel * WINDOW_DAYS + (long) sold30 * leadTimeDays - ((long) onHand + onOrder) * WINDOW_DAYS;
        if (num <= 0) {
            return 0;
        }
        long units = Math.ceilDiv(num, WINDOW_DAYS);
        long pack = Math.max(1, packSize);
        return Math.toIntExact(Math.ceilDiv(units, pack) * pack);
    }

    @Transactional
    public PurchaseDtos.Supplier createSupplier(UUID staffId, String ip, PurchaseDtos.SupplierRequest req) {
        UUID t = tenant.current();
        String name = req.name().trim();
        if (name.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Supplier name is required.");
        }
        UUID id;
        try {
            id = repo.insertSupplier(t, name, blankToNull(req.gstin()), blankToNull(req.vatNo()), blankToNull(req.drugLicence()),
                    blankToNull(req.phone()), blankToNull(req.email()),
                    req.paymentTermsDays() == null ? 30 : req.paymentTermsDays(), req.leadTimeDays() == null ? 2 : req.leadTimeDays());
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "duplicate-supplier", "Supplier already exists", "A supplier with this name already exists.");
        }
        PurchaseDtos.Supplier s = repo.supplier(t, id).orElseThrow();
        record(t, staffId, ip, "pharmacy.supplier_created", "supplier", id, Map.of("paymentTermsDays", s.paymentTermsDays(), "leadTimeDays", s.leadTimeDays()));
        return s;
    }

    @Transactional(readOnly = true)
    public List<PurchaseDtos.Supplier> suppliers() {
        return repo.suppliers(tenant.current());
    }

    @Transactional
    public void setItemSupplier(UUID staffId, String ip, UUID itemId, PurchaseDtos.ItemSupplierRequest req) {
        UUID t = tenant.current();
        if (req.supplierId() != null && repo.supplier(t, req.supplierId()).filter(PurchaseDtos.Supplier::active).isEmpty()) {
            throw ApiException.notFound("The supplier was not found.");
        }
        if (repo.setItemSupplier(t, itemId, req.supplierId(), req.supplierPackSize(), req.leadTimeDays()) == 0) {
            throw ApiException.notFound("The pharmacy item was not found.");
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("supplierId", req.supplierId());
        after.put("supplierPackSize", req.supplierPackSize());
        after.put("leadTimeDays", req.leadTimeDays());
        record(t, staffId, ip, "pharmacy.item_supplier_set", "pharmacy_item", itemId, after);
    }

    @Transactional(readOnly = true)
    public PurchaseDtos.Suggestions suggestions(UUID supplierId) {
        UUID t = tenant.current();
        Map<UUID, PurchaseDtos.SuggestionGroup> groups = new LinkedHashMap<>();
        for (var c : repo.candidates(t, clock.clinicDate(t), supplierId)) {
            int qty = suggestedQty(c.reorderLevel(), c.sold30(), c.leadTimeDays(), c.onHand(), c.onOrder(), c.packSize());
            if (qty > 0) {
                groups.computeIfAbsent(c.supplierId(), k -> new PurchaseDtos.SuggestionGroup(k, c.supplierName(), new ArrayList<>())).lines()
                        .add(new PurchaseDtos.SuggestionLine(c.itemId(), c.itemName(), c.reorderLevel(), c.onHand(), c.onOrder(),
                                BigDecimal.valueOf(c.sold30()).divide(BigDecimal.valueOf(WINDOW_DAYS), 2, RoundingMode.HALF_UP),
                                c.leadTimeDays(), c.packSize(), qty));
            }
        }
        return new PurchaseDtos.Suggestions(List.copyOf(groups.values()));
    }

    /** One draft PO per supplier; unknown supplier or item is 404 before any row is written. */
    @Transactional
    public PurchaseDtos.Orders createOrders(UUID staffId, String ip, PurchaseDtos.OrdersRequest req) {
        UUID t = tenant.current();
        Map<UUID, List<PurchaseDtos.OrderLineRequest>> bySupplier = new LinkedHashMap<>();
        for (var l : req.lines()) {
            bySupplier.computeIfAbsent(l.supplierId(), k -> new ArrayList<>()).add(l);
        }
        UUID[] itemIds = req.lines().stream().map(PurchaseDtos.OrderLineRequest::itemId).distinct().toArray(UUID[]::new);
        if (new HashSet<>(repo.existingItems(t, itemIds)).size() != itemIds.length) {
            throw ApiException.notFound("A pharmacy item in the order was not found.");
        }
        List<PurchaseDtos.Order> out = new ArrayList<>();
        LocalDate today = clock.today(t);
        String fy = finYear(today, clock.region(t));
        for (var e : bySupplier.entrySet()) {
            PurchaseDtos.Supplier s = repo.supplier(t, e.getKey()).filter(PurchaseDtos.Supplier::active)
                    .orElseThrow(() -> ApiException.notFound("The supplier was not found."));
            BigDecimal total = BigDecimal.ZERO;
            for (var l : e.getValue()) {
                total = total.add(lineAmount(l.rate(), l.qty()));
            }
            if (total.compareTo(MAX_TOTAL) > 0) { // purchase_orders.total_amount is numeric(14,2)
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "po-total-too-large", "Order too large", "The order total is above the supported maximum.");
            }
            String number = "PO/" + fy + "/" + String.format("%05d", repo.nextSeq(t, fy));
            UUID po = repo.insertOrder(t, s, e.getValue().size(), staffId, number, fy, total, blankToNull(req.note()));
            int order = 0;
            for (var l : e.getValue()) {
                repo.insertOrderLine(t, po, order++, l.itemId(), l.qty(), l.suggestedQty(), l.rate() == null ? BigDecimal.ZERO : l.rate());
            }
            record(t, staffId, ip, "pharmacy.purchase_order_drafted", "purchase_order", po,
                    Map.of("supplierId", s.id(), "lineCount", order, "poNumber", number, "totalAmount", total));
            out.add(repo.order(t, po).orElseThrow());
        }
        return new PurchaseDtos.Orders(out);
    }

    /** "26-27" for a year that starts in April (India), the calendar year elsewhere: the clinic's region and its own date, not UTC. */
    private static final String REGION_IN = "IN";

    static String finYear(LocalDate day, String region) {
        boolean april = REGION_IN.equals(region);
        int y = april && day.getMonthValue() < 4 ? day.getYear() - 1 : day.getYear();
        return april ? String.format("%02d-%02d", y % 100, (y + 1) % 100) : String.valueOf(y);
    }

    private static final BigDecimal MAX_TOTAL = new BigDecimal("999999999999.99");

    static BigDecimal lineAmount(BigDecimal rate, int qty) {
        return rate == null ? BigDecimal.ZERO : rate.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.HALF_UP);
    }

    @Transactional(readOnly = true)
    public PurchaseDtos.OrderList orders(String status) {
        return new PurchaseDtos.OrderList(repo.list(tenant.current(), blankToNull(status)));
    }

    /** Maker-checker: someone other than the creator approves a draft (any draft, so a clinic can also approve small ones). */
    @Transactional
    public PurchaseDtos.Order approve(UUID staffId, String ip, UUID id) {
        UUID t = tenant.current();
        String status = repo.lockStatus(t, id).orElseThrow(() -> ApiException.notFound("The purchase order was not found."));
        if (!"draft".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "po-not-approvable", "Cannot approve", "Only a draft purchase order can be approved (it is " + status + ").");
        }
        if (repo.createdBy(t, id).equals(staffId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "maker-checker", "Second person needed", "A purchase order must be approved by someone other than its creator.");
        }
        repo.approve(t, id, staffId);
        record(t, staffId, ip, "pharmacy.purchase_order_approved", "purchase_order", id, Map.of("from", "draft", "to", "approved"));
        return repo.order(t, id).orElseThrow();
    }

    /**
     * Sends the supplier a document link (never the content): WhatsApp through the notification port when the supplier has a phone and the
     * clinic has the template, else email after commit. A PO at or above the threshold must be approved first (409 approval-required).
     */
    @Transactional
    public PurchaseDtos.Order send(UUID staffId, String ip, UUID id) {
        UUID t = tenant.current();
        String status = repo.lockStatus(t, id).orElseThrow(() -> ApiException.notFound("The purchase order was not found."));
        if (!"draft".equals(status) && !"approved".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "po-not-sendable", "Cannot send", "Only a draft or approved purchase order can be sent (it is " + status + ").");
        }
        if ("draft".equals(status) && repo.requiresApproval(t, id)) {
            throw new ApiException(HttpStatus.CONFLICT, "approval-required", "Approval required", "This purchase order is above the approval threshold and must be approved by someone other than its creator first.");
        }
        PurchaseDtos.Order po = repo.order(t, id).orElseThrow();
        PurchaseDtos.Supplier s = repo.supplierOfOrder(t, id).orElseThrow();
        String phone = blankToNull(s.phone());
        String mail = blankToNull(s.email());
        String channel = phone != null && notifications.sendable(NotificationPurpose.PURCHASE_ORDER_SENT, "en") ? "whatsapp" : mail != null ? "email" : null;
        if (channel == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "supplier-no-contact", "No way to reach the supplier",
                    "Add a phone (with the WhatsApp template approved) or an email to the supplier first.");
        }
        String token = OpaqueTokens.generate();
        String link = apiBase + "/v1/public/purchase-orders/" + t + "." + token + "/pdf";
        String label = po.poNumber() != null ? po.poNumber() : id.toString().substring(0, 8);
        repo.markSent(t, id, staffId, channel, OpaqueTokens.sha256Hex(token), Instant.now().plus(LINK_TTL));
        if ("whatsapp".equals(channel)) {
            notifications.request(new NotificationRequest(NotificationPurpose.PURCHASE_ORDER_SENT, "purchase_order", id, null, phone, "en",
                    List.of(label, link), null, null, null, "po-sent:" + id));
        } else {
            sendEmailAfterCommit(mail, "Purchase order " + label, "Please find purchase order " + label + " here (valid 30 days):\n" + link + "\n");
        }
        record(t, staffId, ip, "pharmacy.purchase_order_sent", "purchase_order", id, Map.of("from", status, "to", "sent", "channel", channel, "poNumber", label));
        events.publish(t, DomainEventType.PHARMACY_PURCHASE_ORDER_SENT, id,
                Map.of("purchaseOrderId", id, "supplierId", s.id(), "channel", channel, "lineCount", po.lines().size()));
        return repo.order(t, id).orElseThrow();
    }

    /** Best effort: a mail failure is logged, never rolls the send back (the PO is sent; staff can read the link channel in the audit). */
    private void sendEmailAfterCommit(String to, String subject, String body) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    email.send(to, subject, body);
                } catch (RuntimeException e) {
                    log.warn("purchase order email was not delivered: {}", e.toString());
                }
            }
        });
    }

    @Transactional
    public PurchaseDtos.Order cancel(UUID staffId, String ip, UUID id) {
        UUID t = tenant.current();
        String status = repo.lockStatus(t, id).orElseThrow(() -> ApiException.notFound("The purchase order was not found."));
        if ("partially_received".equals(status) || "received".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "po-already-received", "Cannot cancel", "Goods were already received against this purchase order.");
        }
        if ("cancelled".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "po-cancelled", "Already cancelled", "This purchase order is already cancelled.");
        }
        repo.cancel(t, id, staffId);
        record(t, staffId, ip, "pharmacy.purchase_order_cancelled", "purchase_order", id, Map.of("from", status, "to", "cancelled"));
        return repo.order(t, id).orElseThrow();
    }

    @Transactional(readOnly = true)
    public PurchaseDtos.Settings settings() {
        return new PurchaseDtos.Settings(repo.approvalThreshold(tenant.current()));
    }

    @Transactional
    public PurchaseDtos.Settings setSettings(UUID staffId, String ip, PurchaseDtos.SettingsRequest req) {
        UUID t = tenant.current();
        repo.setApprovalThreshold(t, req.approvalThreshold());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("poApprovalThreshold", req.approvalThreshold());
        record(t, staffId, ip, "pharmacy.po_threshold_set", "pharmacy_settings", t, after);
        return new PurchaseDtos.Settings(req.approvalThreshold());
    }

    /**
     * GRN against a PO (called from GoodsReceiptService in its transaction): the PO must be sent or partly received, from the same supplier,
     * and the lines must be items on it. Paid quantities (not free ones) count against what was ordered.
     */
    @Transactional
    void receiveAgainst(UUID staffId, String ip, UUID poId, UUID billSupplierId, Map<UUID, Integer> paidByItem) {
        UUID t = tenant.current();
        String status = repo.lockStatus(t, poId).orElseThrow(() -> ApiException.notFound("The purchase order was not found."));
        if (!"sent".equals(status) && !"partially_received".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "po-not-receivable", "Cannot receive", "Goods can only be received against a sent purchase order (it is " + status + ").");
        }
        if (billSupplierId != null && !billSupplierId.equals(repo.supplierOf(t, poId))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "po-supplier-mismatch", "Wrong supplier", "The bill's supplier is not the supplier of this purchase order.");
        }
        if (!new HashSet<>(repo.orderItems(t, poId)).containsAll(paidByItem.keySet())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "item-not-on-po", "Item not on the purchase order", "A bill line is for an item that is not on this purchase order.");
        }
        String to = repo.applyReceipt(t, poId, paidByItem);
        record(t, staffId, ip, "pharmacy.purchase_order_" + to, "purchase_order", poId, Map.of("from", status, "to", to));
    }

    /** PHL-027: what a delivery is received against. */
    record Receivable(UUID supplierId, String supplierName, List<PurchaseRepository.PoLine> lines, String status) {
    }

    /** Locks the PO for a delivery: 404 unknown, 409 po-cancelled, 409 po-not-receivable unless sent or partially received. */
    @Transactional
    Receivable openForReceipt(UUID poId) {
        UUID t = tenant.current();
        String status = repo.lockStatus(t, poId).orElseThrow(() -> ApiException.notFound("The purchase order was not found."));
        if ("cancelled".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "po-cancelled", "Purchase order cancelled", "This purchase order was cancelled; nothing can be received against it.");
        }
        if (!"sent".equals(status) && !"partially_received".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "po-not-receivable", "Cannot receive", "Goods can only be received against a sent purchase order (it is " + status + ").");
        }
        return new Receivable(repo.supplierOf(t, poId), repo.supplierName(t, poId), repo.poLines(t, poId), status);
    }

    /** PHL-027: moves the PO lines' received quantities and status; audited like {@link #receiveAgainst}. Returns the new status. */
    @Transactional
    String receiveLines(UUID staffId, String ip, UUID poId, String from, Map<UUID, Integer> acceptedByLine) {
        UUID t = tenant.current();
        String to = repo.applyLineReceipts(t, poId, acceptedByLine);
        record(t, staffId, ip, "pharmacy.purchase_order_" + to, "purchase_order", poId, Map.of("from", from, "to", to));
        return to;
    }

    /** The PDF behind a public document link, or empty when the link is unknown, expired or the PO was cancelled. */
    @Transactional(readOnly = true)
    public java.util.Optional<byte[]> publicPdf(String token) {
        UUID t = tenant.current();
        return repo.byViewToken(t, OpaqueTokens.sha256Hex(token)).flatMap(id -> repo.order(t, id)).map(po -> pdf(repo.clinicName(t), t, po));
    }

    /** No patient data on it: clinic, supplier business details, items, quantities and rates. */
    private byte[] pdf(String clinicName, UUID t, PurchaseDtos.Order po) {
        List<String> lines = new ArrayList<>();
        lines.add(clinicName);
        lines.add("PURCHASE ORDER " + (po.poNumber() == null ? "" : po.poNumber()));
        lines.add("Date: " + po.createdAt().atZone(clock.zone(t)).toLocalDate());
        lines.add("");
        lines.add("Supplier: " + po.supplierName());
        if (po.gstin() != null) lines.add("GSTIN: " + po.gstin());
        if (po.vatNo() != null) lines.add("VAT no: " + po.vatNo());
        if (po.drugLicence() != null) lines.add("Drug licence: " + po.drugLicence());
        lines.add("Payment terms: " + po.paymentTermsDays() + " days");
        lines.add("");
        int n = 1;
        for (var l : po.lines()) {
            lines.add(n++ + ". " + l.itemName() + "  qty " + l.qty() + "  rate " + l.rate().toPlainString() + "  amount " + lineAmount(l.rate(), l.qty()).toPlainString());
        }
        lines.add("");
        lines.add("Total: " + po.totalAmount().toPlainString());
        if (po.note() != null) lines.add("Note: " + po.note());
        return SimplePdf.render(lines.stream().map(PurchaseService::latin1).toList());
    }

    private static String latin1(String s) {
        StringBuilder b = new StringBuilder(s.length());
        s.codePoints().forEach(c -> b.append(c < 256 ? (char) c : '?'));
        return b.toString();
    }

    @Transactional(readOnly = true)
    public PurchaseDtos.Order order(UUID id) {
        return repo.order(tenant.current(), id).orElseThrow(() -> ApiException.notFound("The purchase order was not found."));
    }

    private void record(UUID t, UUID staffId, String ip, String action, String entity, UUID id, Map<String, Object> after) {
        String[] actor = actors.findActor(t, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(t, "staff", staffId, actor[0], actor[1], ip, action, entity, id, null, after);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}

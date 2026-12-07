package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.pharmacy.dto.PoReceiptDtos;
import com.nabd.hms.shared.UuidV7;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * PHL-027: a delivery received against its purchase order, in one transaction. Each line fills one PO line: the saleable units
 * (paid - damaged + free) go into the line's batch, damaged units into a separate batch that is quarantined at once, a controlled item
 * gets a register receipt row, the PO's received quantities and status follow the accepted paid units (so a short or damaged delivery
 * leaves the PO open), and the rate difference against the PO is stored. Any refused line rolls everything back. Reuses the PHL-007
 * receipt tables; the supplier is the PO's.
 */
@Service
public class PoReceiptService {

    private final GoodsReceiptRepository repo;
    private final PurchaseService purchases;
    private final StockCommands stock;
    private final ControlledRegisterService register;
    private final PharmacyWorklistRepository worklist;
    private final EventPublisher events;
    private final TenantContext tenant;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;

    PoReceiptService(GoodsReceiptRepository repo, PurchaseService purchases, StockCommands stock, ControlledRegisterService register,
                     PharmacyWorklistRepository worklist, EventPublisher events, TenantContext tenant, ClinicClock clock, AuditService audit,
                     ActorDirectory actors) {
        this.repo = repo;
        this.purchases = purchases;
        this.stock = stock;
        this.register = register;
        this.worklist = worklist;
        this.events = events;
        this.tenant = tenant;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional
    public PoReceiptDtos.Response post(UUID staffId, String ip, UUID poId, PoReceiptDtos.Request req) {
        UUID t = tenant.current();
        LocalDate today = clock.today(t);
        String bill = req.billNumber().trim();
        if (bill.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "The supplier bill number is required.");
        }
        PurchaseService.Receivable po = purchases.openForReceipt(poId);
        Map<UUID, PurchaseRepository.PoLine> poLines = po.lines().stream().collect(Collectors.toMap(PurchaseRepository.PoLine::id, l -> l));
        UUID witnessId = null; // PHL-024: a NDPS/SFDA/MOHAP/MOPH item on the delivery needs a second signer; checked before any stock moves
        if (req.lines().stream().anyMatch(l -> poLines.containsKey(l.poLineId()) && register.needsWitness(poLines.get(l.poLineId()).itemId()))) {
            witnessId = register.confirmWitness(staffId, req.witnessStaffId(), req.witnessPin());
        }
        for (int i = 0; i < req.lines().size(); i++) {
            var l = req.lines().get(i);
            Map<String, Object> at = Map.of("line", i + 1);
            if (!poLines.containsKey(l.poLineId())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "po-line-not-on-po", "Line not on the purchase order",
                        "Line " + (i + 1) + " is not a line of this purchase order.", at);
            }
            if (l.damagedQtyOrZero() > l.qty()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed",
                        "Line " + (i + 1) + ": damaged quantity is more than the quantity delivered.", at);
            }
            if (l.expiryDate().isBefore(today)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "batch-expired", "Batch already expired",
                        "Line " + (i + 1) + " has an expiry date in the past; expired stock cannot be received.", at);
            }
        }
        // B2: damaged units count against the PO line too (accepted units alone leave damaged unbounded)
        Map<UUID, Integer> delivered = new HashMap<>();
        for (var l : req.lines()) {
            PurchaseRepository.PoLine pl = poLines.get(l.poLineId());
            if (delivered.merge(pl.id(), l.qty(), Integer::sum) > pl.qty() - pl.receivedQty()) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "po-over-receipt", "More than ordered",
                        "The delivery (damaged units included) is more than is still open on this purchase order line.");
            }
        }
        String key = po.supplierId().toString();
        if (repo.billExists(t, key, bill)) {
            throw duplicate();
        }
        BigDecimal subtotal = BigDecimal.ZERO;
        for (var l : req.lines()) {
            subtotal = subtotal.add(l.rate().multiply(BigDecimal.valueOf(l.qty())).setScale(2, RoundingMode.HALF_UP));
        }
        UUID receiptId;
        try {
            receiptId = repo.insertReceipt(t, po.supplierId(), po.supplierName(), key, bill, req.billDate(), subtotal, req.lines().size(), staffId, poId);
        } catch (DuplicateKeyException e) { // a concurrent post of the same bill won the unique index
            throw duplicate();
        }
        Map<UUID, Integer> accepted = new HashMap<>();
        Set<UUID> items = new LinkedHashSet<>();
        List<PoReceiptDtos.Line> out = new ArrayList<>();
        int order = 0;
        int damagedTotal = 0;
        int warnings = 0;
        for (var l : req.lines()) {
            PurchaseRepository.PoLine pl = poLines.get(l.poLineId());
            int free = l.freeQtyOrZero();
            int damaged = l.damagedQtyOrZero();
            int saleable = l.qty() - damaged + free;
            BigDecimal eff = GoodsReceiptService.effectiveRate(l.rate(), l.qty(), free);
            BigDecimal variance = l.rate().subtract(pl.rate());
            BigDecimal pct = pl.rate().signum() > 0 ? variance.multiply(BigDecimal.valueOf(100)).divide(pl.rate(), 2, RoundingMode.HALF_UP) : null;
            String batchNo = l.batchNo().trim();
            UUID lineId = UuidV7.next();
            UUID batchId = null;
            UUID damagedBatchId = null;
            String reason = "PO " + bill;
            if (saleable > 0) {
                var r = stock.receiveBatch(pl.itemId(), new BatchReceipt(batchNo, l.expiryDate(), l.mrp(), eff, saleable, null, po.supplierId(), lineId), staffId, reason);
                batchId = r.batchId();
                register.recordReceipt(pl.itemId(), batchId, saleable, r.stock().qtyAfter(), staffId, witnessId);
            }
            if (damaged > 0) { // never saleable: its own batch, quarantined in the same transaction (the suffix keeps it apart from earlier ones)
                String dmgNo = batchNo.substring(0, Math.min(batchNo.length(), 45)) + "-DMG-" + lineId.toString().substring(24);
                var r = stock.receiveBatch(pl.itemId(), new BatchReceipt(dmgNo, l.expiryDate(), l.mrp(), eff, damaged, null, po.supplierId(), lineId), staffId, reason + " (damaged)");
                damagedBatchId = r.batchId();
                stock.quarantine(damagedBatchId, "damaged");
                register.recordReceipt(pl.itemId(), damagedBatchId, damaged, r.stock().qtyAfter(), staffId, witnessId);
            }
            repo.insertPoLine(t, lineId, receiptId, order++, pl.itemId(), pl.id(), batchId, damagedBatchId, batchNo, l.expiryDate(), l.mrp(), l.rate(), l.qty(), free,
                    damaged, l.taxRateOrZero(), eff, l.rate().multiply(BigDecimal.valueOf(l.qty())).setScale(2, RoundingMode.HALF_UP), variance, pct);
            accepted.merge(pl.id(), l.qty() - damaged, Integer::sum);
            items.add(pl.itemId());
            damagedTotal += damaged;
            boolean warn = variance.signum() > 0;
            warnings += warn ? 1 : 0;
            out.add(new PoReceiptDtos.Line(pl.id(), pl.itemId(), batchId, damagedBatchId, l.qty() - damaged, damaged, variance, pct, warn));
        }
        String status = purchases.receiveLines(staffId, ip, poId, po.status(), accepted);
        String[] actor = actors.findActor(t, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(t, "staff", staffId, actor[0], actor[1], ip, "pharmacy.goods_receipt_posted", "goods_receipt", receiptId, null,
                Map.of("lineCount", req.lines().size(), "subtotal", subtotal, "purchaseOrderId", poId, "damagedUnits", damagedTotal, "rateWarnings", warnings));
        events.publish(t, DomainEventType.PHARMACY_GRN_POSTED, receiptId,
                Map.of("receiptId", receiptId, "poId", poId, "itemIds", items.stream().map(UUID::toString).toList()));
        int waiting = worklist.countWaiting(t, items.toArray(UUID[]::new)); // PHL-015
        return new PoReceiptDtos.Response(receiptId, status, subtotal, waiting, out);
    }

    private static ApiException duplicate() {
        return new ApiException(HttpStatus.CONFLICT, "duplicate-supplier-bill", "Bill already posted", "This supplier bill number was already posted.");
    }
}

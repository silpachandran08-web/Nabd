package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.pharmacy.dto.PurchaseDtos;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PHL-025: suppliers, reorder suggestions from the 30-day sales rollup and one draft purchase order per supplier.
 * shortcut: on-order counts draft and sent PO lines until a PO is received or cancelled, and nothing moves a PO out of draft yet;
 * upgrade when PO send/receive (PHL-026/027) links goods receipts to purchase_order_id.
 */
@Service
public class PurchaseService {

    static final int WINDOW_DAYS = 30;

    private final PurchaseRepository repo;
    private final TenantContext tenant;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;

    PurchaseService(PurchaseRepository repo, TenantContext tenant, ClinicClock clock, AuditService audit, ActorDirectory actors) {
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
            throw notFound("The supplier was not found.");
        }
        if (repo.setItemSupplier(t, itemId, req.supplierId(), req.supplierPackSize(), req.leadTimeDays()) == 0) {
            throw notFound("The pharmacy item was not found.");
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
            throw notFound("A pharmacy item in the order was not found.");
        }
        List<PurchaseDtos.Order> out = new ArrayList<>();
        for (var e : bySupplier.entrySet()) {
            PurchaseDtos.Supplier s = repo.supplier(t, e.getKey()).filter(PurchaseDtos.Supplier::active)
                    .orElseThrow(() -> notFound("The supplier was not found."));
            UUID po = repo.insertOrder(t, s, e.getValue().size(), staffId);
            int order = 0;
            for (var l : e.getValue()) {
                repo.insertOrderLine(t, po, order++, l.itemId(), l.qty(), l.suggestedQty());
            }
            record(t, staffId, ip, "pharmacy.purchase_order_drafted", "purchase_order", po, Map.of("supplierId", s.id(), "lineCount", order));
            out.add(repo.order(t, po).orElseThrow());
        }
        return new PurchaseDtos.Orders(out);
    }

    @Transactional(readOnly = true)
    public PurchaseDtos.Order order(UUID id) {
        return repo.order(tenant.current(), id).orElseThrow(() -> notFound("The purchase order was not found."));
    }

    private void record(UUID t, UUID staffId, String ip, String action, String entity, UUID id, Map<String, Object> after) {
        String[] actor = actors.findActor(t, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(t, "staff", staffId, actor[0], actor[1], ip, action, entity, id, null, after);
    }

    private static ApiException notFound(String detail) {
        return new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", detail);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}

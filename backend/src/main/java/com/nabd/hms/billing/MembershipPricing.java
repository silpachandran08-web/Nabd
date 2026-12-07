package com.nabd.hms.billing;

import com.nabd.hms.billing.CheckoutModels.LineItemInput;
import com.nabd.hms.billing.MembershipRepository.Locked;
import com.nabd.hms.billing.dto.Memberships;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * FIN-031: what a patient's membership does to a bill at checkout. The patient's active enrolments (as a linked member, any of them) are
 * locked first, so two checkouts of one family never spend the same included unit (guarded like a package redemption); each matching line
 * then takes included units while any are left (the line's price comes off as a MEMBER discount) and the plan's member percentage comes
 * off whatever is still payable. Both ride the discount ledger with the reason MEMBER, applied automatically: no discount right and no
 * owner approval. A line whose units are exhausted is billed at its normal price and the result carries a notice.
 */
@Service
class MembershipPricing {

    static final String REASON = "member";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /** Units of one entitlement spent on one charge line of this bill. */
    record Use(UUID enrolmentId, String code, String chargeCode, int units) {
    }

    record Result(List<BillingPricing.DiscountInput> discounts, List<Use> uses, boolean exhausted) {
        static final Result NONE = new Result(List.of(), List.of(), false);

        BigDecimal total() {
            return discounts.stream().map(BillingPricing.DiscountInput::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    private final MembershipRepository repo;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;

    MembershipPricing(MembershipRepository repo, ClinicClock clock, AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
    }

    /** True for the ledger rows this class writes; they never count toward the FIN-018 approval threshold. */
    static boolean isMember(BillingPricing.DiscountInput d) {
        return REASON.equals(d.reasonCode());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    Result price(UUID tenantId, UUID patientId, List<LineItemInput> items, BigDecimal room) {
        if (patientId == null || items.isEmpty() || room.signum() <= 0) return Result.NONE;
        List<Locked> enrolments = repo.lockActiveFor(tenantId, patientId, clock.today(tenantId));
        if (enrolments.isEmpty()) return Result.NONE;

        Map<String, Integer> left = new HashMap<>(); // enrolmentId|code -> units still included
        for (Locked l : enrolments) {
            for (Memberships.Entitlement e : l.plan().entitlements()) {
                left.put(l.enrolment().id() + "|" + e.code(), e.total() - repo.used(tenantId, l.enrolment().id(), e.code()));
            }
        }
        Map<String, Use> uses = new LinkedHashMap<>();
        Map<BigDecimal, BigDecimal> percentTotals = new LinkedHashMap<>();
        BigDecimal included = BigDecimal.ZERO;
        boolean exhausted = false;
        for (LineItemInput li : items) {
            BigDecimal unit = li.unitPrice();
            if (unit.signum() <= 0) continue;
            int remainingQty = li.quantity();
            boolean matched = false;
            for (Locked l : enrolments) {
                for (Memberships.Entitlement e : l.plan().entitlements()) {
                    if (!covers(e.head(), li)) continue;
                    matched = true;
                    String key = l.enrolment().id() + "|" + e.code();
                    int take = Math.min(remainingQty, Math.max(0, left.get(key)));
                    if (take == 0) continue;
                    left.merge(key, -take, Integer::sum);
                    remainingQty -= take;
                    included = included.add(unit.multiply(BigDecimal.valueOf(take)));
                    uses.merge(key + "|" + li.chargeCode(), new Use(l.enrolment().id(), e.code(), li.chargeCode(), take),
                            (a, b) -> new Use(a.enrolmentId(), a.code(), a.chargeCode(), a.units() + b.units()));
                }
            }
            if (matched && remainingQty > 0) exhausted = true;
            if (remainingQty == 0) continue;
            BigDecimal pct = bestPercent(enrolments, li);
            if (pct.signum() > 0) {
                BigDecimal off = unit.multiply(BigDecimal.valueOf(remainingQty)).multiply(pct).divide(HUNDRED, 2, RoundingMode.HALF_UP);
                percentTotals.merge(pct, off, BigDecimal::add);
            }
        }
        List<BillingPricing.DiscountInput> out = new ArrayList<>();
        BigDecimal room2 = room;
        if (included.signum() > 0) {
            BigDecimal a = included.min(room2);
            out.add(new BillingPricing.DiscountInput("amount", a, a, REASON, "Included in plan"));
            room2 = room2.subtract(a);
        }
        for (var p : percentTotals.entrySet()) {
            BigDecimal a = p.getValue().min(room2);
            if (a.signum() <= 0) continue;
            out.add(new BillingPricing.DiscountInput("percent", p.getKey(), a, REASON, "Member discount " + p.getKey().stripTrailingZeros().toPlainString() + "%"));
            room2 = room2.subtract(a);
        }
        return new Result(out, new ArrayList<>(uses.values()), exhausted);
    }

    private static boolean covers(String head, LineItemInput li) {
        return head.equalsIgnoreCase(li.chargeCode()) || (li.category() != null && head.equalsIgnoreCase(li.category()));
    }

    private static BigDecimal bestPercent(List<Locked> enrolments, LineItemInput li) {
        BigDecimal best = BigDecimal.ZERO;
        for (Locked l : enrolments) {
            for (Memberships.MemberDiscount d : l.plan().discounts()) {
                if (covers(d.head(), li) && d.percent().compareTo(best) > 0) best = d.percent();
            }
        }
        return best;
    }

    /** After the invoice lines exist: one usage row per unit, tied to the member and the invoice line, and one audit row. */
    @Transactional(propagation = Propagation.MANDATORY)
    void record(UUID tenantId, UUID staffId, String ip, UUID patientId, UUID invoiceId, Result r) {
        if (r.uses().isEmpty()) return;
        for (Use u : r.uses()) {
            UUID line = repo.lineId(tenantId, invoiceId, u.chargeCode()).orElse(null);
            for (int i = 0; i < u.units(); i++) repo.insertUsage(tenantId, u.enrolmentId(), patientId, u.code(), invoiceId, line);
        }
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElse(new ActorDirectory.Actor(staffId, "Unknown", "Unknown", false));
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, "billing.membership_used", "invoice", invoiceId, null,
                Map.of("units", r.uses().stream().mapToInt(Use::units).sum(), "discount", r.total().toPlainString()));
    }

    /** A voided invoice gives its included units back (the usage rows stay, marked voided). */
    @Transactional(propagation = Propagation.MANDATORY)
    void release(UUID tenantId, UUID invoiceId) {
        repo.voidUsage(tenantId, invoiceId);
    }
}

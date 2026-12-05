package com.nabd.hms.packages;

import com.nabd.hms.billing.CheckoutService;
import com.nabd.hms.billing.dto.PaymentRequest;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.packages.PackageInstalmentSchedule.Part;
import com.nabd.hms.packages.PackagePlanRepository.InstalmentRow;
import com.nabd.hms.packages.PackagePlanRepository.PlanRow;
import com.nabd.hms.packages.dto.PaymentPlanRequests;
import com.nabd.hms.packages.dto.PaymentPlanResponse;
import com.nabd.hms.shared.money.Money;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * FIN-026: a package sold on 2-4 instalments. The invoice is raised in full at sale (tax point 'at_sale'); the schedule tracks
 * receivables. The plan is agreed (timestamp and channel stored), the first instalment is collected, and only then are sessions
 * bookable. Each instalment is a payment on the one invoice, so day-close and dues see it like any other payment.
 */
@Service
@Transactional
class PackagePlanService {

    private final PackagePlanRepository plans;
    private final PackageRepository repo;
    private final CheckoutService checkout;
    private final AuditService audit;
    private final EventPublisher events;
    private final ActorDirectory actors;
    private final ClinicClock clock;

    PackagePlanService(PackagePlanRepository plans, PackageRepository repo, CheckoutService checkout,
                       AuditService audit, EventPublisher events, ActorDirectory actors, ClinicClock clock) {
        this.plans = plans;
        this.repo = repo;
        this.checkout = checkout;
        this.audit = audit;
        this.events = events;
        this.actors = actors;
        this.clock = clock;
    }

    /** Called inside the sale transaction once the instance exists. totalMinor is the invoice total the schedule splits. */
    void createForSale(UUID tenantId, UUID staffId, UUID instanceId, long totalMinor, String currency, Integer count, Integer intervalDays) {
        if (count == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "instalments-required", "Instalments required",
                    "Choose 2 to 4 instalments for an instalment sale.");
        }
        int interval = intervalDays == null ? PackageInstalmentSchedule.DEFAULT_INTERVAL_DAYS : intervalDays;
        if (totalMinor < count) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "plan-not-allowed-for-package", "Plan not allowed",
                    "This package total is too small to split into " + count + " instalments.");
        }
        UUID planId = UUID.randomUUID();
        plans.insertPlan(planId, tenantId, instanceId, totalMinor, currency, interval);
        for (Part p : PackageInstalmentSchedule.of(totalMinor, count, interval, clock.today(tenantId))) {
            plans.insertInstalment(tenantId, planId, p.seq(), p.dueOn(), p.amountMinor());
        }
        repo.insertEvent(tenantId, instanceId, "sold", "Instalment plan · " + count + " instalments, awaiting patient agreement", null, staffId);
    }

    PaymentPlanResponse response(UUID tenantId, UUID instanceId) {
        return plans.findPlan(tenantId, instanceId).map(p -> toResponse(tenantId, p)).orElse(null);
    }

    /** Sessions need the first instalment in. A package sold in full has no plan and is never blocked here. */
    void requireFirstInstalmentPaid(UUID tenantId, UUID instanceId) {
        PlanRow plan = plans.findPlan(tenantId, instanceId).orElse(null);
        if (plan != null && plans.listInstalments(tenantId, plan.id()).stream().anyMatch(i -> i.seq() == 1 && !"paid".equals(i.status()))) {
            throw new ApiException(HttpStatus.CONFLICT, "first-instalment-unpaid", "First instalment unpaid",
                    "Sessions can be booked once the patient has agreed the plan and the first instalment is collected.");
        }
    }

    public Map<String, Object> agree(UUID tenantId, UUID staffId, UUID instanceId, PaymentPlanRequests.Agree req) {
        if (!repo.lockInstance(tenantId, instanceId)) {
            throw ApiException.notFound();
        }
        PlanRow plan = plans.findPlan(tenantId, instanceId).orElseThrow(ApiException::notFound);
        if (!plans.markAgreed(tenantId, plan.id(), req.channel(), staffId, blankToNull(req.evidenceRef()))) {
            throw new ApiException(HttpStatus.CONFLICT, "already-agreed", "Already agreed", "This plan was already agreed or is no longer open.");
        }
        PlanRow agreed = plans.findPlan(tenantId, instanceId).orElseThrow();
        repo.insertEvent(tenantId, instanceId, "plan_agreed", "Agreed by " + req.channel(), null, staffId);
        record(tenantId, staffId, "packages.plan_agreed", plan.id(), Map.of("status", plan.status()),
                Map.of("status", "active", "channel", req.channel()));
        return Map.of("agreedAt", agreed.agreedAt(), "channel", agreed.agreedChannel());
    }

    public PaymentPlanResponse payInstalment(UUID tenantId, UUID staffId, UUID instanceId, int seq, PaymentPlanRequests.PayInstalment req) {
        if (!repo.lockInstance(tenantId, instanceId)) {
            throw ApiException.notFound();
        }
        PackageModels.InstanceRow instance = repo.findInstance(tenantId, instanceId).orElseThrow(ApiException::notFound);
        PlanRow plan = plans.findPlan(tenantId, instanceId).orElseThrow(ApiException::notFound);
        if (!"active".equals(plan.status()) || !"active".equals(instance.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "plan-not-collectable", "Plan can't take payments",
                    "pending_agreement".equals(plan.status())
                            ? "The patient has not agreed this plan yet."
                            : "This plan is " + plan.status() + " and can't take payments.");
        }
        List<InstalmentRow> rows = plans.listInstalments(tenantId, plan.id());
        InstalmentRow next = rows.stream().filter(r -> "due".equals(r.status())).findFirst().orElse(null);
        InstalmentRow target = rows.stream().filter(r -> r.seq() == seq).findFirst().orElseThrow(ApiException::notFound);
        if (next == null || next.seq() != target.seq()) {
            throw new ApiException(HttpStatus.CONFLICT, "instalment-not-next", "Not the next instalment",
                    next == null ? "Every instalment is already paid." : "Instalment " + next.seq() + " is the next one to collect.");
        }
        BigDecimal amount = new Money(target.amountMinor(), Currency.getInstance(plan.currency())).amount();
        checkout.recordPayment(tenantId, instance.invoiceId(), staffId, new PaymentRequest(req.method(), amount, blankToNull(req.reference())));
        UUID paymentId = plans.latestPayment(tenantId, instance.invoiceId());
        if (!plans.markPaid(tenantId, target.id(), paymentId)) {
            throw new ApiException(HttpStatus.CONFLICT, "instalment-already-paid", "Already paid", "This instalment was already collected.");
        }
        repo.insertEvent(tenantId, instanceId, "instalment_paid", "Instalment " + seq + " of " + rows.size() + " · " + amount.toPlainString(), null, staffId);
        record(tenantId, staffId, "packages.instalment_paid", plan.id(), Map.of("seq", seq, "status", "due"),
                Map.of("seq", seq, "status", "paid", "amountMinor", target.amountMinor(), "method", req.method()));
        events.publish(tenantId, DomainEventType.PACKAGE_INSTALMENT_PAID, target.id(),
                Map.of("instanceId", instanceId, "seq", seq, "amountMinor", target.amountMinor()));
        if (rows.stream().allMatch(r -> r.seq() == seq || "paid".equals(r.status()))) {
            plans.complete(tenantId, plan.id()); // the Payment-Pending sub-state clears: it is derived from the unpaid instalments
        }
        return response(tenantId, instanceId);
    }

    /** Paid and unpaid portions of the live instalment plans, for the liability report. */
    BigDecimal[] liveTotals(UUID tenantId, String currency) {
        long[] t = plans.liveTotals(tenantId);
        Currency c = Currency.getInstance(currency);
        return new BigDecimal[]{new Money(t[0], c).amount(), new Money(t[1], c).amount()};
    }

    private PaymentPlanResponse toResponse(UUID tenantId, PlanRow p) {
        Currency c = Currency.getInstance(p.currency());
        List<InstalmentRow> rows = plans.listInstalments(tenantId, p.id());
        boolean pending = rows.stream().anyMatch(r -> "due".equals(r.status()));
        return new PaymentPlanResponse(p.id().toString(), p.kind(), p.status(), pending ? "payment_pending" : null,
                new Money(p.totalMinor(), c).amount(), p.currency(), p.taxPoint(), p.agreedAt(), p.agreedChannel(),
                rows.stream().map(r -> new PaymentPlanResponse.Instalment(r.seq(), r.dueOn(), new Money(r.amountMinor(), c).amount(),
                        r.status(), r.paidAt())).toList());
    }

    private void record(UUID tenantId, UUID staffId, String action, UUID planId, Object before, Object after) {
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), null, action, "package_payment_plan", planId, before, after);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}

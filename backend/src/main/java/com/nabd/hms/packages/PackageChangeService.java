package com.nabd.hms.packages;

import com.nabd.hms.billing.CheckoutService;
import com.nabd.hms.billing.DayCloseService;
import com.nabd.hms.billing.RefundService;
import com.nabd.hms.billing.api.PackageInvoicing;
import com.nabd.hms.billing.dto.PaymentRequest;
import com.nabd.hms.billing.dto.RefundRequestRequest;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.organization.api.SeriesAllocator;
import com.nabd.hms.packages.PackageModels.InstanceItemRow;
import com.nabd.hms.packages.PackageModels.InstanceRow;
import com.nabd.hms.packages.PackageModels.PackageItemRow;
import com.nabd.hms.packages.PackageModels.PackageRow;
import com.nabd.hms.packages.dto.InstanceResponse;
import com.nabd.hms.packages.dto.PackageTransferDtos.ChangePreview;
import com.nabd.hms.packages.dto.PackageTransferDtos.ChangeRequest;
import com.nabd.hms.packages.dto.PackageTransferDtos.ChangeResponse;
import com.nabd.hms.packages.dto.SellPackageRequest;
import com.nabd.hms.shared.money.Money;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * FIN-029: upgrade or downgrade. The credit is what the package refund rule gives back for the unused sessions (used ones at the
 * single-session list price, PKG-08), issued as one credit note on the old invoice, applied to the new package's invoice as a
 * payment, and the old instance ends as 'replaced'. A credit larger than the new total refunds the difference through the refund
 * request flow (maker-checker, no fee). Tenant: the request's transaction is already bound; nothing here sets it.
 */
@Service
public class PackageChangeService {

    private final PackageRepository repo;
    private final PackagePlanRepository plans;
    private final PackageInstanceService instances;
    private final CheckoutService checkout;
    private final RefundService refunds;
    private final PackageInvoicing billing;
    private final SeriesAllocator series;
    private final DayCloseService dayClose;
    private final PackageMessagingService messaging;
    private final ClinicClock clock;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;

    PackageChangeService(PackageRepository repo, PackagePlanRepository plans, PackageInstanceService instances, CheckoutService checkout,
                         RefundService refunds, PackageInvoicing billing, SeriesAllocator series, DayCloseService dayClose,
                         PackageMessagingService messaging, ClinicClock clock, ActorDirectory actors, AuditService audit, EventPublisher events) {
        this.repo = repo;
        this.plans = plans;
        this.instances = instances;
        this.checkout = checkout;
        this.refunds = refunds;
        this.billing = billing;
        this.series = series;
        this.dayClose = dayClose;
        this.messaging = messaging;
        this.clock = clock;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
    }

    /** The credit preview the desk shows before confirming. Read only; the sale itself re-computes under the instance lock. */
    @Transactional(readOnly = true)
    public ChangePreview preview(UUID tenantId, UUID instanceId, UUID targetPackageId) {
        InstanceRow instance = repo.findInstance(tenantId, instanceId).orElseThrow(ApiException::notFound);
        PackageRow target = target(tenantId, instance, targetPackageId);
        String currency = instances.currency(tenantId);
        long credit = instances.refund(instance, repo.listInstanceItems(tenantId, instanceId), currency).refundMinor();
        long total = newTotalMinor(tenantId, target, currency);
        return new ChangePreview(target.name(), currency, credit, total, Math.max(total - credit, 0), Math.max(credit - total, 0));
    }

    @Transactional
    public ChangeResponse change(UUID tenantId, UUID staffId, UUID instanceId, ChangeRequest req) {
        if (!repo.lockInstance(tenantId, instanceId)) {
            throw ApiException.notFound();
        }
        InstanceRow old = repo.findInstance(tenantId, instanceId).orElseThrow(ApiException::notFound);
        String status = PackageInstanceService.effectiveStatus(old, clock.today(tenantId));
        if (!"active".equals(status) && !"grace".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "instance-not-active", "Package not active", "This package is " + status + ".", Map.of("code", "INSTANCE_NOT_ACTIVE"));
        }
        if (repo.hasPendingRefund(tenantId, instanceId)) {
            throw new ApiException(HttpStatus.CONFLICT, "refund-pending", "Refund pending", "A refund is awaiting approval for this package.");
        }
        var plan = plans.findPlan(tenantId, instanceId);
        if (plan.isPresent() && plans.listInstalments(tenantId, plan.get().id()).stream().anyMatch(i -> !"paid".equals(i.status()))) {
            throw new ApiException(HttpStatus.CONFLICT, "instalments-open", "Instalments still open", "Finish paying the instalment plan first.");
        }
        PackageRow target = target(tenantId, old, req.targetPackageId());
        List<InstanceItemRow> items = repo.listInstanceItems(tenantId, instanceId);
        if (old.invoiceId() == null || items.stream().anyMatch(i -> i.invoiceLineId() == null)) {
            throw new ApiException(HttpStatus.CONFLICT, "change-not-supported", "Cannot change this package", "This package has no invoice lines to credit.");
        }
        String currency = instances.currency(tenantId);
        PackageSplit.Refund r = instances.refund(old, items, currency);
        long credit = r.refundMinor();
        if (credit < 1) {
            throw new ApiException(HttpStatus.CONFLICT, "nothing-to-credit", "Nothing to credit", "Every session is used, so there is nothing to carry over.");
        }
        dayClose.requireTodayOpen(tenantId); // the credit note and the payment land on today; day lock before any number is drawn
        SeriesAllocator.Allocation note = series.allocate(SeriesAllocator.Kind.CREDIT_NOTE);
        long[] applied = new long[2]; // [credit used, new invoice total]
        UUID[] creditNoteId = new UUID[1];
        UUID[] refundRequestId = new UUID[1];

        InstanceResponse created = instances.sell(tenantId, staffId,
                new SellPackageRequest(old.patientId(), target.id(), null, null, "full", null, null), (invoiceId, totalMinor, cur) -> {
                    long use = PackageChangeMath.applied(credit, totalMinor);
                    applied[0] = use;
                    applied[1] = totalMinor;
                    List<PackageChangeMath.Credit> scaled = PackageChangeMath.scale(r.lines().stream()
                            .map(l -> new PackageChangeMath.Credit(l.refundTaxableMinor(), l.refundTaxMinor())).toList(), use);
                    List<PackageInvoicing.CreditLine> lines = new ArrayList<>();
                    for (int i = 0; i < items.size(); i++) {
                        lines.add(new PackageInvoicing.CreditLine(items.get(i).invoiceLineId(), scaled.get(i).taxableMinor(), scaled.get(i).taxMinor()));
                    }
                    creditNoteId[0] = billing.creditNote(tenantId, staffId, old.invoiceId(), note.seriesId(), note.formatted(), lines);
                    checkout.recordPayment(tenantId, invoiceId, staffId, new PaymentRequest("other", amount(use, cur), "CN " + note.formatted()));
                    if (credit > use) { // downgrade: the difference goes back through the refund flow, no fee
                        refundRequestId[0] = refunds.request(old.invoiceId(), staffId, null, new RefundRequestRequest(null, amount(credit - use, cur),
                                "package_downgrade", "Downgrade to " + target.name(), null)).id();
                    } else if (totalMinor > use && req.paymentMethod() != null) {
                        checkout.recordPayment(tenantId, invoiceId, staffId, new PaymentRequest(req.paymentMethod(), amount(totalMinor - use, cur)));
                    }
                });

        UUID newId = UUID.fromString(created.id());
        long total = applied[1];
        long payable = Math.max(total - credit, 0);
        long refund = Math.max(credit - total, 0);
        repo.markReplaced(tenantId, instanceId, newId);
        messaging.stop(tenantId, instanceId); // no nudges for a replaced package
        repo.insertEvent(tenantId, instanceId, "replaced", "Replaced by " + target.name() + " · credit note " + note.formatted(), null, staffId);
        repo.insertEvent(tenantId, newId, "replaced", "Replaces " + old.packageName() + " · credit " + amount(applied[0], currency), null, staffId);
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, "packages.changed", "package_instance", instanceId,
                Map.of("packageId", old.packageId(), "status", old.status()),
                Map.of("newInstanceId", newId, "targetPackageId", target.id(), "creditMinor", credit, "payableMinor", payable, "refundMinor", refund));
        events.publish(tenantId, DomainEventType.PACKAGE_INSTANCE_REPLACED, instanceId, Map.of("oldInstanceId", instanceId, "newInstanceId", newId));
        return new ChangeResponse(creditNoteId[0], newId, UUID.fromString(created.invoiceId()), credit,
                refund > 0 ? null : payable, refund > 0 ? refund : null, refundRequestId[0]);
    }

    private PackageRow target(UUID tenantId, InstanceRow old, UUID targetPackageId) {
        PackageRow target = repo.findPackage(tenantId, targetPackageId).orElseThrow(ApiException::notFound);
        if (!"on_sale".equals(target.status())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "package-not-on-sale", "Package not on sale", "This package isn't on sale right now.");
        }
        if (target.id().equals(old.packageId())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "same-package", "Same package", "Choose a different package to change to.");
        }
        return target;
    }

    /** Price, plus an estimate of the tax when the price is tax-exclusive (the sale itself gives the exact figure). */
    private long newTotalMinor(UUID tenantId, PackageRow target, String currency) {
        long price = Money.of(target.price(), currency).amountMinor();
        if (target.taxInclusive()) {
            return price;
        }
        List<PackageItemRow> items = repo.listItems(tenantId, target.id());
        long[] share = PackageSplit.allocate(price, items.stream()
                .mapToLong(i -> Money.of(i.unitListPrice().multiply(BigDecimal.valueOf(i.quantity())), currency).amountMinor()).toArray());
        long tax = 0;
        for (int i = 0; i < items.size(); i++) {
            tax += BigDecimal.valueOf(share[i]).multiply(items.get(i).taxRatePercent()).movePointLeft(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
        }
        return price + tax;
    }

    private static BigDecimal amount(long minor, String currency) {
        return new Money(minor, java.util.Currency.getInstance(currency)).amount();
    }
}

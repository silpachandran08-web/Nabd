package com.nabd.hms.packages;

import com.nabd.hms.billing.api.InvoiceLinks;
import com.nabd.hms.billing.dto.PaymentRequest;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.packages.dto.SellPackageRequest;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.shared.money.Money;
import com.nabd.hms.shared.payments.PackageLinkPort;
import com.nabd.hms.shared.payments.PackageOrderSettler;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * COM-045: a patient buys a treatment package in WhatsApp. The chat lists only packages flagged 'sell on WhatsApp' (on sale and
 * tax-inclusive, so the link price is the invoice total). Buy creates a pending {@code package_orders} row and a payment link;
 * nothing else exists until the gateway reports the link paid. Then {@link #settle} (called inside the payment-intent transaction)
 * sells the package through the desk's own sale path (tax invoice, instance, payment, billing.package.sold.v1 with channel
 * 'whatsapp'), once per order. The card and the invoice link go out from that event ({@link #sendInvoiceLink}, COM-044's card).
 * No external call runs inside a transaction: the gateway order is made between two short ones.
 */
@Service
public class PackageOrderService implements PackageOrderSettler {

    /** A link not paid in 24 h expires (the gateway refuses payment after it). */
    static final Duration LINK_TTL = Duration.ofHours(24);

    public record Offer(UUID packageId, String name, long priceMinor, String currency, long savingMinor) {
    }

    public record Catalogue(List<Offer> packages, boolean lastOrderExpired) {
    }

    public record Created(UUID orderId, String paymentLinkUrl, Instant expiresAt) {
    }

    private final PackageOrderRepository repo;
    private final PackageRepository packages;
    private final PackageInstanceService instances;
    private final com.nabd.hms.billing.CheckoutService checkout;
    private final PackageLinkPort links;
    private final InvoiceLinks invoiceLinks;
    private final PatientRefs refs;
    private final TenantScope scope;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final RegionRules regions;
    private final AuditService audit;
    private final com.nabd.hms.iam.api.ActorDirectory actors;

    PackageOrderService(PackageOrderRepository repo, PackageRepository packages, PackageInstanceService instances,
                        com.nabd.hms.billing.CheckoutService checkout, PackageLinkPort links, InvoiceLinks invoiceLinks, PatientRefs refs,
                        TenantScope scope, TenantContext tenantContext, ClinicClock clock, RegionRules regions, AuditService audit,
                        com.nabd.hms.iam.api.ActorDirectory actors) {
        this.actors = actors;
        this.repo = repo;
        this.packages = packages;
        this.instances = instances;
        this.checkout = checkout;
        this.links = links;
        this.invoiceLinks = invoiceLinks;
        this.refs = refs;
        this.scope = scope;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.regions = regions;
        this.audit = audit;
    }

    /** What the chat lists: the flagged packages with price and the sum-of-parts saving (PR-01), and whether the patient's last link expired. */
    public Catalogue catalogue(UUID tenantId, String patientRef) {
        return scope.run(tenantId, () -> {
            UUID patientId = patient(patientRef);
            repo.expireDue(tenantId, clock.now());
            String currency = currency(tenantId);
            List<Offer> offers = repo.sellable(tenantId).stream().map(p -> {
                BigDecimal parts = packages.listItems(tenantId, p.id()).stream()
                        .map(i -> i.unitListPrice().multiply(BigDecimal.valueOf(i.quantity()))).reduce(BigDecimal.ZERO, BigDecimal::add);
                long price = Money.of(p.price(), currency).amountMinor();
                return new Offer(p.id(), p.name(), price, currency, Math.max(0, Money.of(parts, currency).amountMinor() - price));
            }).toList();
            return new Catalogue(offers, repo.lastOrderExpired(tenantId, patientId));
        });
    }

    /** Creates (or returns the open) order and its payment link. No package instance exists afterwards. */
    public Created create(UUID tenantId, String patientRef, UUID packageId) {
        record Start(UUID orderId, UUID patientId, long minor, String currency, Created reuse) {
        }
        Start s = scope.run(tenantId, () -> {
            UUID patientId = patient(patientRef);
            Instant now = clock.now();
            repo.expireDue(tenantId, now);
            packages.findPackage(tenantId, packageId).orElseThrow(ApiException::notFound);
            if (!repo.isSellable(tenantId, packageId)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "not-sellable-on-whatsapp", "Not sold on WhatsApp",
                        "This package is not sold on WhatsApp.", Map.of("code", "NOT_SELLABLE_ON_WHATSAPP"));
            }
            if (packages.hasActiveInstance(tenantId, patientId, packageId)) {
                throw new ApiException(HttpStatus.CONFLICT, "package-already-active", "Package already active",
                        "This patient already has an active copy of this package.", Map.of("code", "PACKAGE_ALREADY_ACTIVE"));
            }
            if (!links.gatewayConnected(tenantId)) {
                throw new ApiException(HttpStatus.CONFLICT, "gateway-not-connected", "No payment gateway connected",
                        "The clinic has no payment gateway connected.", Map.of("code", "GATEWAY_NOT_CONNECTED"));
            }
            Optional<PackageOrderRepository.Order> open = repo.openOrder(tenantId, patientId, packageId, now);
            if (open.isPresent() && open.get().paymentIntentId() != null) { // a second tap (or a retry) gets the same open link
                Optional<PackageLinkPort.Link> link = links.find(open.get().paymentIntentId());
                if (link.isPresent()) {
                    return new Start(open.get().id(), patientId, 0, null, new Created(open.get().id(), link.get().url(), open.get().expiresAt()));
                }
            }
            String currency = currency(tenantId);
            long minor = Money.of(packages.findPackage(tenantId, packageId).orElseThrow().price(), currency).amountMinor();
            UUID orderId = open.map(PackageOrderRepository.Order::id).orElseGet(() -> repo.insert(tenantId, patientId, packageId, minor, currency, now.plus(LINK_TTL)));
            return new Start(orderId, patientId, minor, currency, null);
        });
        if (s.reuse() != null) {
            return s.reuse();
        }
        PackageLinkPort.Link link;
        try {
            link = links.create(tenantId, s.orderId(), s.patientId(), s.minor(), s.currency()); // the gateway call: outside any transaction
        } catch (RuntimeException e) {
            scope.run(tenantId, () -> repo.cancel(tenantId, s.orderId())); // nothing was created for it
            throw e;
        }
        scope.run(tenantId, () -> {
            repo.attachLink(tenantId, s.orderId(), link.intentId(), link.expiresAt());
            audit.record(tenantId, "system", null, "Patient (WhatsApp)", "Patient", null, "packages.order_created", "package_order", s.orderId(),
                    null, Map.of("packageId", packageId, "amountMinor", s.minor(), "intentId", link.intentId()));
        });
        return new Created(s.orderId(), link.url(), link.expiresAt());
    }

    /** Owner/desk: the flag that lists the package in WhatsApp. Only a tax-inclusive package can be listed (see {@link PackageOrderRepository#sellable}). */
    @Transactional
    public void setSellOnWhatsapp(UUID tenantId, UUID staffId, UUID packageId, boolean enabled) {
        var pkg = packages.findPackage(tenantId, packageId).orElseThrow(ApiException::notFound);
        if (enabled && !pkg.taxInclusive()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "not-sellable-on-whatsapp", "Not sold on WhatsApp",
                    "Only a tax-inclusive package can be sold on WhatsApp: the link price must equal the invoice total.", Map.of("code", "NOT_SELLABLE_ON_WHATSAPP"));
        }
        boolean was = repo.sellOnWhatsapp(tenantId, packageId);
        repo.setSellOnWhatsapp(tenantId, packageId, enabled);
        if (was != enabled) {
            var actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
            audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, "packages.sell_on_whatsapp_changed", "package", packageId,
                    Map.of("sellOnWhatsapp", was), Map.of("sellOnWhatsapp", enabled));
        }
    }

    /** The daily-ish sweep: links past their expiry become 'expired' and create nothing. */
    @Transactional
    public int expireDue() {
        UUID tenantId = tenantContext.current();
        return repo.expireDue(tenantId, clock.now());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void settle(UUID tenantId, UUID intentId, UUID orderId, long paidMinor, String currency, String gatewayRef) {
        PackageOrderRepository.Order order = repo.lock(tenantId, orderId).orElseThrow(ApiException::notFound);
        if ("paid".equals(order.status())) {
            return; // idempotent: a second payment event for the same order sells nothing
        }
        long price = Money.of(packages.findPackage(tenantId, order.packageId()).orElseThrow(ApiException::notFound).price(), order.currency()).amountMinor();
        if (price != order.amountMinor()) { // the clinic re-priced the package while the link was open: money moved at another price, a person decides
            throw new ApiException(HttpStatus.CONFLICT, "order-price-changed", "Package price changed",
                    "The package price changed after the link was created.", Map.of("code", "ORDER_PRICE_CHANGED"));
        }
        UUID staffId = repo.createdBy(tenantId, order.packageId()); // shortcut: invoice, payment and sale need a staff actor; the package's creator stands in (DECISIONS_PENDING)
        var instance = instances.sell(tenantId, staffId, new SellPackageRequest(order.patientId(), order.packageId(), "upi", null, "full", null, null),
                new PackageInstanceService.Settlement() {
                    @Override
                    public void settle(UUID invoiceId, long totalMinor, String cur) {
                        long pay = Math.min(totalMinor, paidMinor);
                        checkout.recordPayment(tenantId, invoiceId, staffId,
                                new PaymentRequest("upi", new Money(pay, Currency.getInstance(cur)).amount(), gatewayRef), "gw-" + intentId);
                    }

                    @Override
                    public String note() {
                        return "WhatsApp payment link";
                    }
                }, "whatsapp");
        repo.markPaid(tenantId, orderId, UUID.fromString(instance.id()), clock.now());
        audit.record(tenantId, "system", null, "Payment gateway", "System", null, "packages.order_paid", "package_order", orderId, null,
                Map.of("instanceId", instance.id(), "intentId", intentId, "amountMinor", paidMinor));
    }

    /** From billing.package.sold.v1 (channel whatsapp): the tax invoice as a secure link, once per order. */
    @Transactional
    public void sendInvoiceLink(UUID instanceId) {
        UUID tenantId = tenantContext.current();
        PackageOrderRepository.Order order = repo.byInstance(tenantId, instanceId).orElse(null);
        if (order == null || order.invoiceLinkSentAt() != null) {
            return;
        }
        var row = packages.findInstance(tenantId, instanceId).orElse(null);
        if (row == null || row.invoiceId() == null) {
            return;
        }
        if (invoiceLinks.send(repo.createdBy(tenantId, order.packageId()), row.invoiceId())) {
            repo.markInvoiceLinkSent(tenantId, order.id(), clock.now());
        }
    }

    private UUID patient(String patientRef) {
        return refs.patientIdFor(patientRef).orElseThrow(ApiException::notFound);
    }

    private String currency(UUID tenantId) {
        return regions.region(clock.region(tenantId)).currency();
    }
}

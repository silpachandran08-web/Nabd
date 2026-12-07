package com.nabd.hms.billing;

import com.nabd.hms.shared.persistence.PrimaryOnly;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.billing.dto.CheckoutContextResponse;
import com.nabd.hms.billing.dto.CheckoutRequest;
import com.nabd.hms.billing.dto.ChargeResponse;
import com.nabd.hms.billing.dto.InvoiceResponse;
import com.nabd.hms.billing.dto.LineItemResponse;
import com.nabd.hms.billing.dto.OtcChargesResponse;
import com.nabd.hms.billing.dto.PaymentRequest;
import com.nabd.hms.billing.dto.PaymentResponse;
import com.nabd.hms.billing.dto.PrescribedItemResponse;
import com.nabd.hms.billing.dto.VoidInvoiceRequest;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.organization.api.OrganizationConfig;
import com.nabd.hms.organization.api.SeriesAllocator;
import com.nabd.hms.shared.money.Money;
import com.nabd.hms.queue.api.VisitCommands;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.nabd.hms.billing.CheckoutModels.ChargeRow;
import static com.nabd.hms.billing.CheckoutModels.InvoiceRow;
import static com.nabd.hms.billing.CheckoutModels.LineItemInput;
import static com.nabd.hms.billing.CheckoutModels.LineItemRow;
import static com.nabd.hms.billing.CheckoutModels.QueueEntryContext;

/**
 * NB-162: line items + quantity + discount + per-line tax -> a total that "can never be typed over"
 * (the wireframe's own words) — every figure here is derived from line items, never accepted as a
 * raw override. Round-off is to the nearest whole currency unit, matching the wireframe's example.
 * Payment recording is intentionally thin (method + amount, no gateway) — that's NB-168.
 */
@PrimaryOnly // OPS-011: safety read, never from the replica
@Service
public class CheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);
    private static final Set<String> BILLING_CHECKPOINT_STATUSES = Set.of("billing_pending", "checkout_pending");

    private final CheckoutRepository repo;
    private final TenantContext tenantContext;
    private final VisitCommands visitCommands; // PLT-035: billing moves a visit only through the visit module's API
    private final OrganizationConfig departmentService;

    private final ClinicClock clock;

    private final DayCloseService dayClose;
    private final AuditService auditService;
    private final EventPublisher eventPublisher;
    private final BillingPricing pricing;
    private final com.nabd.hms.pharmacy.RxGate rxGate;

    private final ActorDirectory actors;
    private final com.nabd.hms.organization.api.RegionRules regions;
    private final SeriesAllocator series;
    private final com.nabd.hms.billing.tax.TaxService tax;
    private final PaymentActedBy paymentActedBy; // IDC-011
    private final com.nabd.hms.organization.api.ClinicPolicies policies;
    private final DiscountApprovalService approvals; // FIN-018
    private final PayerSplitService payerSplit; // FIN-036
    private final GatewayRefundRepository advances; // FIN-021
    private final com.nabd.hms.billing.einvoice.EinvoiceService einvoices; // FIN-011
    private final EstimateBilling estimates; // FIN-030
    private final MembershipPricing membership; // FIN-031

    CheckoutService(CheckoutRepository repo, TenantContext tenantContext,
                     OrganizationConfig departmentService, ClinicClock clock, DayCloseService dayClose,
                     AuditService auditService, VisitCommands visitCommands,
                     EventPublisher eventPublisher, BillingPricing pricing, com.nabd.hms.pharmacy.RxGate rxGate, ActorDirectory actors,
                     com.nabd.hms.organization.api.RegionRules regions, SeriesAllocator series,
                     com.nabd.hms.billing.tax.TaxService tax, PaymentActedBy paymentActedBy, com.nabd.hms.organization.api.ClinicPolicies policies,
                     DiscountApprovalService approvals, PayerSplitService payerSplit, GatewayRefundRepository advances,
                     com.nabd.hms.billing.einvoice.EinvoiceService einvoices, EstimateBilling estimates, MembershipPricing membership) {
        this.membership = membership;
        this.estimates = estimates;
        this.einvoices = einvoices;
        this.payerSplit = payerSplit;
        this.advances = advances;
        this.approvals = approvals;
        this.paymentActedBy = paymentActedBy;
        this.policies = policies;
        this.tax = tax;
        this.regions = regions;
        this.series = series;
        this.actors = actors;
        this.rxGate = rxGate;
        this.visitCommands = visitCommands;
        this.eventPublisher = eventPublisher;
        this.pricing = pricing;
        this.auditService = auditService;
        this.dayClose = dayClose;
        this.clock = clock;
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.departmentService = departmentService;
    }

    @Transactional
    public CheckoutContextResponse getCheckoutContext(UUID tenantId, UUID queueEntryId) {
        tenantContext.set(tenantId);
        QueueEntryContext ctx = repo.findQueueEntryContext(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        String patientName = repo.findPatientName(tenantId, ctx.patientId()).orElse("Unknown patient");
        String doctorName = repo.findStaffName(tenantId, ctx.doctorId()).orElse("Unknown doctor");
        ConsultationTier.Context tierCtx = tierContext(tenantId, queueEntryId, ctx);
        boolean followUpEligible = tierCtx.followUpEligible();
        List<ChargeResponse> charges = repo.listActiveCharges(tenantId).stream().map(this::toChargeResponse).toList();
        List<UUID> ordered = repo.pendingChargeItemIds(tenantId, queueEntryId); // PHL-043: lab orders of this visit, pre-loaded like a finished procedure
        List<ChargeResponse> pendingProcedures = java.util.stream.Stream.concat(
                repo.listPendingProcedures(tenantId, queueEntryId).stream().map(this::toChargeResponse),
                charges.stream().filter(c -> ordered.contains(c.id()))).toList();
        List<PrescribedItemResponse> prescribedItems = repo.findSignedPrescriptionItems(tenantId, queueEntryId).stream()
                .map(p -> new PrescribedItemResponse(p.id(), p.drugName(), p.dosage(), p.frequency(), p.duration(), p.instructions(),
                        p.quantity(), p.quantity() == null ? BigDecimal.ZERO : p.quantity().subtract(p.dispensed()).max(BigDecimal.ZERO)))
                .toList();
        return new CheckoutContextResponse(queueEntryId, patientName, doctorName,
                ctx.hasAppointment() ? "Appointment" : "Walk-in", followUpEligible, currencyFor(tenantId), charges,
                pendingProcedures, prescribedItems, ctx.departmentId(), ctx.queueStatus(),
                suggestedLines(tenantId, charges, tierCtx));
    }

    /** FIN-015/016: the follow-up window comes from the clinic policy (default 7 days), the anchor from the last full-price visit, the urgent flag from the check-in. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private ConsultationTier.Context tierContext(UUID tenantId, UUID queueEntryId, QueueEntryContext ctx) {
        int window = policies.policyValue(tenantId, "follow_up_window_days").map(String::trim).filter(v -> v.matches("\\d{1,2}"))
                .map(Integer::parseInt).orElse(ConsultationTier.DEFAULT_WINDOW_DAYS);
        java.time.LocalDate last = repo.lastFullPriceVisit(tenantId, ctx.patientId(), ctx.doctorId());
        Integer days = last == null ? null : (int) java.time.temporal.ChronoUnit.DAYS.between(last, clock.clinicDate(tenantId));
        return new ConsultationTier.Context(ctx.doctorId(), days, window, repo.isUrgent(tenantId, queueEntryId));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private List<CheckoutContextResponse.SuggestedLine> suggestedLines(UUID tenantId, List<ChargeResponse> charges, ConsultationTier.Context tc) {
        List<CheckoutContextResponse.SuggestedLine> out = new java.util.ArrayList<>();
        var heads = repo.findCatalogueCharges(tenantId, charges.stream().filter(c -> ConsultationTier.isConsultation(c.category())).map(ChargeResponse::code).toList());
        for (ChargeResponse c : charges) {
            if (!ConsultationTier.isConsultation(c.category())) continue;
            BigDecimal emergency = heads.get(c.code()).emergencyAmount();
            BigDecimal fee = repo.findDoctorFee(tenantId, c.id(), tc.doctorId());
            var pick = ConsultationTier.suggest(c.category(), c.baseAmount(), fee, c.followUpAmount(), emergency, tc);
            out.add(new CheckoutContextResponse.SuggestedLine(c.code(), c.name(), pick.tier(), pick.price(), pick.reason(),
                    fee != null ? fee : c.baseAmount(), tc.followUpEligible() ? c.followUpAmount() : null, emergency));
        }
        return out;
    }

    @Transactional
    public InvoiceResponse getExistingInvoice(UUID tenantId, UUID queueEntryId) {
        tenantContext.set(tenantId);
        InvoiceRow row = repo.findInvoiceByQueueEntry(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        return toInvoiceResponse(tenantId, row);
    }

    /**
     * NB-355: a department's flow can bill at more than one point — an interim consultation-fee
     * stop (billing_pending) as well as the terminal one (checkout_pending). The first billing
     * checkpoint for a visit creates the invoice; every later one (interim or terminal) appends to
     * the SAME invoice and recomputes its totals rather than rejecting with "invoice exists" — one
     * evolving invoice per visit, not one per checkpoint. lineItems may be empty at a later
     * checkpoint (e.g. the terminal checkout when nothing new was charged since the last stop —
     * "checkout with 0 payment"); it must be non-empty the first time a visit is billed.
     */
    @Transactional
    public InvoiceResponse checkout(UUID tenantId, UUID queueEntryId, UUID staffId, boolean canDiscount, String ip, CheckoutRequest req) {
        tenantContext.set(tenantId);
        dayClose.requireTodayOpen(tenantId);
        QueueEntryContext ctx = repo.findQueueEntryContext(tenantId, queueEntryId).orElseThrow(ApiException::notFound);

        List<String> sequence = departmentService.resolveStatusSequence(tenantId, ctx.departmentId());
        int currentIndex = sequence.indexOf(ctx.queueStatus());
        if (!BILLING_CHECKPOINT_STATUSES.contains(ctx.queueStatus()) || currentIndex < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "not-checkout-pending", "Not ready for checkout",
                    "This visit isn't at a billing stop yet — its status is " + ctx.queueStatus() + ".");
        }

        ConsultationTier.Context tierCtx = tierContext(tenantId, queueEntryId, ctx);
        if (req.discountOrZero().signum() > 0 || !req.discountsOrEmpty().isEmpty()) BillingPricing.requireDiscountRight(canDiscount);
        requireEstimateItems(req.lineItems(), ctx.patientId());
        List<LineItemInput> lineItems = pricing.resolveLines(tenantId, req.lineItems(), tierCtx, canDiscount, false, staffId);
        rxGate.check(tenantId, ctx.patientId(), rxLines(lineItems), staffId, ip); // PHL-001: before anything is written
        Optional<InvoiceRow> existing = repo.findInvoiceByQueueEntry(tenantId, queueEntryId);
        existing.ifPresent(CheckoutService::rejectVoid);
        UUID invoiceId;
        if (existing.isEmpty()) {
            if (lineItems.isEmpty()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "line-items-required", "Add at least one charge",
                        "Add at least one charge before checking out.");
            }
            Totals t = computeTotals(null, lineItems, List.of(), BigDecimal.ZERO, req, canDiscount, ctx.patientId());
            UUID approvalId = gate(tenantId, queueEntryId, t, List.of(), BigDecimal.ZERO, req);
            invoiceId = repo.insertInvoice(tenantId, queueEntryId, ctx.patientId(), ctx.doctorId(),
                    t.subtotal(), t.discount(), t.tax(), t.roundOff(), t.total(), staffId, series.allocate(SeriesAllocator.Kind.INVOICE));
            repo.insertLineItems(tenantId, invoiceId, t.items(), staffId);
            tax.persist(invoiceId, t.computation());
            repo.insertDiscounts(tenantId, invoiceId, t.newDiscounts(), staffId, approvalId);
            membership.record(tenantId, staffId, ip, ctx.patientId(), invoiceId, t.member()); // FIN-031
            noticeIfExhausted(t.member());
            if (approvalId != null) approvals.markUsed(tenantId, approvalId, invoiceId);
            auditPricing(tenantId, staffId, ip, invoiceId, lineItems, t.newDiscounts(), BigDecimal.ZERO);
            String issuedCurrency = currencyFor(tenantId);
            eventPublisher.publish(tenantId, com.nabd.hms.common.DomainEventType.INVOICE_ISSUED, invoiceId, java.util.Map.of(
                    "invoiceId", invoiceId, "visitId", queueEntryId, "totalMinor", Money.of(t.total(), issuedCurrency).amountMinor(),
                    "discountMinor", Money.of(t.discount(), issuedCurrency).amountMinor(), "currency", issuedCurrency,
                    "hasOverrides", lineItems.stream().anyMatch(li -> li.overrideReasonCode() != null))); // FIN-003
            log.info("invoice {} created for queue entry {} by {} (tenant {}, total {})",
                    invoiceId, queueEntryId, staffId, tenantId, t.total());
        } else {
            invoiceId = existing.get().id();
            InvoiceRow locked = repo.lockInvoice(tenantId, invoiceId).orElseThrow(ApiException::notFound); // serialises with payments
            List<LineItemRow> existingItems = repo.findLineItems(tenantId, invoiceId);
            BigDecimal earlier = repo.sumDiscounts(tenantId, invoiceId);
            Totals t = computeTotals(invoiceId, lineItems, existingItems, earlier, req, canDiscount, ctx.patientId());
            UUID approvalId = gate(tenantId, queueEntryId, t, existingItems, earlier, req);
            if (!lineItems.isEmpty()) {
                repo.appendLineItems(tenantId, invoiceId, t.items(), repo.nextLineItemOrder(tenantId, invoiceId), staffId);
            }
            tax.persist(invoiceId, t.computation());
            if (locked.paid().compareTo(t.total()) > 0) {
                throw new ApiException(HttpStatus.CONFLICT, "total-below-paid", "Total is below what was paid",
                        "This invoice already has " + locked.paid().toPlainString() + " paid, which is more than the new total.");
            }
            repo.insertDiscounts(tenantId, invoiceId, t.newDiscounts(), staffId, approvalId);
            membership.record(tenantId, staffId, ip, ctx.patientId(), invoiceId, t.member()); // FIN-031
            noticeIfExhausted(t.member());
            if (approvalId != null) approvals.markUsed(tenantId, approvalId, invoiceId);
            auditPricing(tenantId, staffId, ip, invoiceId, lineItems, t.newDiscounts(), earlier);
            repo.updateInvoiceTotals(tenantId, invoiceId, t.subtotal(), t.discount(), t.tax(), t.roundOff(), t.total(),
                    InvoiceStatus.derive(locked.status(), t.total(), locked.paid()));
            log.info("invoice {} extended at queue entry {} by {} (tenant {}, new total {})",
                    invoiceId, queueEntryId, staffId, tenantId, t.total());
        }
        estimates.linkToInvoice(invoiceId, req.lineItems()); // FIN-030: "From estimate EST-0012" items are tied to their bill lines
        payerSplit.apply(tenantId, queueEntryId, invoiceId); // FIN-036: nothing happens unless the visit is insured
        applyAdvances(tenantId, invoiceId, ctx.patientId(), staffId); // FIN-021: a held booking deposit pays first
        repo.markProceduresBilled(tenantId, queueEntryId); // NB-146: whatever wasn't already billed at this visit never will be pending again
        repo.markPendingChargesBilled(tenantId, queueEntryId, invoiceId, lineItems.stream().map(LineItemInput::catalogueId).toList()); // PHL-043

        // Closes the loop NB-102 left open: a doctor's "Complete consultation" moves a visit to
        // checkout_pending; billing finishing at the TERMINAL checkpoint is what finally moves it
        // to completed. An interim (billing_pending) checkpoint advances to whatever this
        // department's configured flow puts next — the visit continues, it doesn't end here.
        // PLT-035 / MF-28: at the terminal stop the bill is settled first (billing.invoice.settled.v1, same transaction), then the
        // visit is completed through VisitCommands; both commit or neither does. Any balance left is carried as dues (FIN-014).
        String nextStatus = sequence.get(currentIndex + 1);
        if ("completed".equals(nextStatus)) {
            eventPublisher.publish(tenantId, com.nabd.hms.common.DomainEventType.INVOICE_SETTLED, invoiceId, java.util.Map.of(
                    "invoiceId", invoiceId, "visitId", queueEntryId, "settledAt", clock.now(), "settledBy", staffId));
            visitCommands.completeVisit(tenantId, staffId, queueEntryId, ctx.queueStatus());
            einvoices.onIssued(invoiceId); // FIN-011: the bill is final here; an interim stop may still add lines
        } else {
            visitCommands.advanceAfterBilling(tenantId, staffId, queueEntryId, ctx.queueStatus(), nextStatus);
        }

        return toInvoiceResponse(tenantId, repo.findInvoice(tenantId, invoiceId).orElseThrow());
    }

    /**
     * FIN-021: the patient's held advances (paid booking deposits), oldest first, pay the patient's balance through the FIN-001 path;
     * the rest stays held. The key carries the amount already used, so a repeated checkpoint never applies the same money twice.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // runs inside the caller's tx / TenantScope.run
    private void applyAdvances(UUID tenantId, UUID invoiceId, UUID patientId, UUID staffId) {
        if (patientId == null) return;
        for (var adv : advances.lockHeld(tenantId, patientId)) {
            InvoiceRow inv = repo.lockInvoice(tenantId, invoiceId).orElseThrow(ApiException::notFound);
            long balance = Money.of(inv.due().subtract(inv.paid()), adv.currency()).amountMinor();
            long use = Math.min(balance, adv.heldMinor());
            if (use <= 0) return;
            String key = "adv-" + adv.id() + "-" + adv.appliedMinor();
            recordPayment(tenantId, invoiceId, staffId, new PaymentRequest("referral_reward".equals(adv.source()) ? "other" : "upi", // COM-059: clinic credit moved no money through UPI
                    new Money(use, java.util.Currency.getInstance(adv.currency())).amount(), adv.gatewayRef()), key);
            advances.tagPayment(tenantId, key, adv.provider(), adv.gatewayRef());
            long applied = adv.appliedMinor() + use;
            advances.applied(adv.id(), applied, applied >= adv.amountMinor() ? "applied" : "held", clock.now());
            auditService.record(tenantId, "staff", staffId, "Staff", "Staff", null, "billing.advance_applied", "invoice", invoiceId, null,
                    java.util.Map.of("advanceId", adv.id(), "amountMinor", use, "remainingMinor", adv.amountMinor() - applied));
        }
    }

    /** NB-186: a counter sale — no queue entry, no patient, no doctor. Same charge list, same
     * dispense-and-decrement-stock path (CheckoutRepository.insertLineItems), just no queue to close. */
    @Transactional
    public OtcChargesResponse getOtcCharges(UUID tenantId) {
        tenantContext.set(tenantId);
        requireOtcAvailable(tenantId);
        List<ChargeResponse> charges = repo.listActiveCharges(tenantId).stream().map(this::toChargeResponse).toList();
        return new OtcChargesResponse(currencyFor(tenantId), charges);
    }

    @Transactional
    public InvoiceResponse otcCheckout(UUID tenantId, UUID staffId, boolean canDiscount, String ip, CheckoutRequest req) {
        tenantContext.set(tenantId); // the bound tenant stays at this baselined call site; counterSale runs inside an already bound one
        return counterSale(tenantId, staffId, canDiscount, ip, req, true);
    }

    /** PHL-014: a prescription dispense is the same sale but not an "OTC sale completed" for the event consumers (otcEvent false). */
    @Transactional
    public InvoiceResponse counterSale(UUID tenantId, UUID staffId, boolean canDiscount, String ip, CheckoutRequest req, boolean otcEvent) {
        requireOtcAvailable(tenantId);
        if (req.customerId() != null && repo.findPatientName(tenantId, req.customerId()).isEmpty()) { // PHL-033: only this clinic's customer; the FK alone would take another clinic's id
            throw new ApiException(HttpStatus.NOT_FOUND, "customer-not-found", "Customer not found", "The customer on this sale is not on this clinic's list.");
        }
        InvoiceResponse inv = settle(tenantId, staffId, standaloneInvoice(tenantId, staffId, req.customerId(), req, "OTC", canDiscount, false, ip), req);
        if (otcEvent) eventPublisher.publish(tenantId, com.nabd.hms.common.DomainEventType.PHARMACY_OTC_SALE_COMPLETED, inv.id(), java.util.Map.of(
                "invoiceId", inv.id(), "lineCount", inv.lineItems().size(),
                "totalMinor", Money.of(inv.total(), inv.currency()).amountMinor(), "currency", inv.currency()));
        return inv;
    }

    /** PHL-057: a patient-bound invoice with no visit (the lab desk's walk-in); catalogue lines only, payments taken with it. */
    @Transactional
    public InvoiceResponse directInvoice(UUID tenantId, UUID staffId, String ip, UUID patientId, CheckoutRequest req) {
        InvoiceResponse inv = standaloneInvoice(tenantId, staffId, patientId, req, "walk-in", false, false, ip);
        List<PaymentRequest> pay = req.payments();
        if (pay != null && pay.size() == 1 && pay.get(0).amount() == null) { // one payment without an amount: the whole bill, tax included
            PaymentRequest p = pay.get(0);
            req = new CheckoutRequest(req.lineItems(), req.discount(), req.discounts(), req.buyerGstin(), req.discountApprovalId(), List.of(new PaymentRequest(p.method(), inv.total(), p.reference())));
        }
        return settle(tenantId, staffId, inv, req);
    }

    /** PHL-019: the counter takes the money with the sale (split tender = several rows); all of it or the sale rolls back. */
    private InvoiceResponse settle(UUID tenantId, UUID staffId, InvoiceResponse inv, CheckoutRequest req) {
        List<PaymentRequest> payments = req.payments() == null ? List.of() : req.payments();
        if (!payments.isEmpty()) {
            BigDecimal tendered = payments.stream().map(PaymentRequest::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (tendered.compareTo(inv.total()) != 0) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "payment-mismatch", "Payments do not match the total",
                        "The payments add up to " + tendered.toPlainString() + " but the bill is " + inv.total().toPlainString() + ".",
                        java.util.Map.of("total", inv.total()));
            }
            for (PaymentRequest p : payments) inv = recordPayment(tenantId, inv.id(), staffId, p, null);
        }
        return inv;
    }

    /** E14 Treatment Packages: a package sale is also a standalone invoice — no queue entry, but
     * (unlike an OTC sale) a real patient. Reuses the same total/tax/round-off computation. */
    @Transactional
    public InvoiceResponse sellPackageInvoice(UUID tenantId, UUID staffId, UUID patientId, CheckoutRequest req) {
        return standaloneInvoice(tenantId, staffId, patientId, req, "package", true, true, null);
    }

    /**
     * FIN-025: the package sale invoiced from its components: one line per component at its allocated share (quantity 1, so the line
     * total is exact to the minor unit), the tax class from the component's price-list head through the tax engine, and with a
     * tax-inclusive bundle the tax back-calculated out of each line. list_unit_price carries what the component costs bought
     * separately (the printed "you save"). The line is not linked to the head, so a stocked take-home item is not dispensed here.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public com.nabd.hms.billing.api.PackageInvoicing.Issued sellPackageComponents(UUID tenantId, UUID staffId, UUID patientId, boolean taxInclusive,
                                                                                 List<com.nabd.hms.billing.api.PackageInvoicing.Component> components) {
        dayClose.requireTodayOpen(tenantId);
        String currency = currencyFor(tenantId);
        List<LineItemInput> items = new java.util.ArrayList<>();
        List<com.nabd.hms.billing.tax.TaxService.InLine> in = new java.util.ArrayList<>();
        for (var c : components) {
            items.add(new LineItemInput(c.code(), c.quantity() > 1 ? c.name() + " x " + c.quantity() : c.name(), "Package", 1,
                    money(c.allocatedMinor(), currency), c.fallbackRatePercent(), null, money(c.listValueMinor(), currency), "custom",
                    null, null, null, false, null, null, null));
            in.add(new com.nabd.hms.billing.tax.TaxService.InLine("new" + in.size(), c.allocatedMinor(), c.chargeCatalogueId(),
                    c.fallbackRatePercent(), false, null, false, false, null, taxInclusive));
        }
        var computed = tax.compute(null, in, 0, null);
        var r = computed.result();
        for (int i = 0; i < items.size(); i++) items.set(i, items.get(i).withTaxRate(computed.meta().get(i).rate()));
        var number = series.allocate(SeriesAllocator.Kind.INVOICE);
        UUID invoiceId = repo.insertInvoice(tenantId, null, patientId, null, money(r.subtotalMinor(), currency), BigDecimal.ZERO,
                money(r.taxMinor(), currency), money(r.roundOffMinor(), currency), money(r.totalMinor(), currency), staffId, number);
        repo.insertLineItems(tenantId, invoiceId, items, staffId);
        tax.persist(invoiceId, computed);
        List<LineItemRow> stored = repo.findLineItems(tenantId, invoiceId);
        List<com.nabd.hms.billing.api.PackageInvoicing.Line> lines = new java.util.ArrayList<>();
        for (int i = 0; i < stored.size(); i++) {
            lines.add(new com.nabd.hms.billing.api.PackageInvoicing.Line(stored.get(i).id(), r.lines().get(i).taxableMinor(),
                    r.lines().get(i).taxMinor(), computed.meta().get(i).category()));
        }
        log.info("package invoice {} created by {} (tenant {}, total {})", invoiceId, staffId, tenantId, money(r.totalMinor(), currency));
        return new com.nabd.hms.billing.api.PackageInvoicing.Issued(invoiceId, number.formatted(), r.taxMinor(), r.totalMinor(), lines);
    }

    /** FIN-025: the active price-list heads a package component can be linked to. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public List<com.nabd.hms.billing.api.PackageInvoicing.ChargeHead> packageChargeHeads(UUID tenantId) {
        return repo.listActiveCharges(tenantId).stream()
                .map(c -> new com.nabd.hms.billing.api.PackageInvoicing.ChargeHead(c.id(), c.code(), c.name(), c.category())).toList();
    }

    private InvoiceResponse standaloneInvoice(UUID tenantId, UUID staffId, UUID patientId, CheckoutRequest req, String kind,
                                              boolean canDiscount, boolean trusted, String ip) {
        tenantContext.set(tenantId);
        dayClose.requireTodayOpen(tenantId);
        if (req.lineItems().isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "line-items-required", "Add at least one charge",
                    "Add at least one charge before checking out.");
        }
        if (!trusted && (req.discountOrZero().signum() > 0 || !req.discountsOrEmpty().isEmpty())) BillingPricing.requireDiscountRight(canDiscount);
        List<LineItemInput> items = pricing.resolveLines(tenantId, req.lineItems(), ConsultationTier.Context.NONE, canDiscount, trusted, staffId);
        // H-04: a free-text line has no is_rx flag, so an Rx-only drug typed in by name would skip the gate. The counter sells catalogue items only.
        if (!trusted && items.stream().anyMatch(i -> i.catalogueId() == null)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "free-text-not-allowed", "Only price-list items at the counter",
                    "Counter sales can only bill items from the price list. Add the item to the price list first.");
        }
        // PHL-001: a counter sale of an Rx line needs a signed in-system prescription (the invoice then carries that patient)
        // or, PHL-020, a recorded outside prescription line.
        UUID rxPatient = trusted ? null : rxGate.check(tenantId, patientId, rxLines(items), staffId, ip);
        // PHL-023: the second confirmation of a flagged schedule class, checked before the invoice number is taken
        java.util.function.Consumer<UUID> counterSale = trusted ? null : rxGate.checkCounterSale(tenantId, counterLines(items, req.lineItems()), staffId, ip);
        Totals t = computeTotals(null, items, List.of(), BigDecimal.ZERO, req, canDiscount, trusted ? null : patientId);
        UUID approvalId = trusted ? null : gate(tenantId, null, t, List.of(), BigDecimal.ZERO, req);

        UUID invoiceId = repo.insertInvoice(tenantId, null, patientId != null ? patientId : rxPatient, null, t.subtotal(), t.discount(), t.tax(),
                t.roundOff(), t.total(), staffId, series.allocate(SeriesAllocator.Kind.INVOICE));
        repo.insertLineItems(tenantId, invoiceId, t.items(), staffId);
        tax.persist(invoiceId, t.computation());
        repo.insertDiscounts(tenantId, invoiceId, t.newDiscounts(), staffId, approvalId);
        membership.record(tenantId, staffId, ip, patientId, invoiceId, t.member()); // FIN-031
        noticeIfExhausted(t.member());
        if (approvalId != null) approvals.markUsed(tenantId, approvalId, invoiceId);
        if (!trusted) auditPricing(tenantId, staffId, ip, invoiceId, items, t.newDiscounts(), BigDecimal.ZERO);
        if (!trusted) counterSale.accept(invoiceId);
        einvoices.onIssued(invoiceId); // FIN-011
        log.info("{} invoice {} created by {} (tenant {}, total {})", kind, invoiceId, staffId, tenantId, t.total());

        return toInvoiceResponse(tenantId, repo.findInvoice(tenantId, invoiceId).orElseThrow());
    }

    private static List<com.nabd.hms.pharmacy.RxGate.Line> rxLines(List<LineItemInput> items) {
        return items.stream().map(i -> new com.nabd.hms.pharmacy.RxGate.Line(i.chargeCode(), i.catalogueId(), i.isRx(), i.quantity(),
                i.prescriptionItemId(), i.paperRxLineId())).toList();
    }

    /** PHL-023: a confirmation given for a charge code covers every line of that code on the bill. */
    private static List<com.nabd.hms.pharmacy.RxGate.CounterLine> counterLines(List<LineItemInput> items, List<com.nabd.hms.billing.dto.LineItemRequest> requested) {
        java.util.Map<String, String> acks = new java.util.HashMap<>();
        for (var r : requested) if (r.scheduleAckReason() != null) acks.putIfAbsent(r.chargeCode(), r.scheduleAckReason());
        return items.stream().map(i -> new com.nabd.hms.pharmacy.RxGate.CounterLine(i.chargeCode(), i.catalogueId(), acks.get(i.chargeCode()))).toList();
    }

    private record Totals(BigDecimal subtotal, BigDecimal discount, BigDecimal tax, BigDecimal roundOff, BigDecimal total,
                          List<BillingPricing.DiscountInput> newDiscounts, List<LineItemInput> items,
                          com.nabd.hms.billing.tax.TaxService.Computation computation, MembershipPricing.Result member) {
    }

    /** NB-355: totals over new (not-yet-persisted) line items plus, when extending an
     * already-created invoice, whatever's already on it. FIN-003: the invoice discount is the ledger sum —
     * {@code earlierDiscount} (rows from earlier checkpoints) plus this request's new rows, capped by the combined subtotal.
     * FIN-008: the discount is allocated to the lines before tax, and the tax engine returns every figure in minor units;
     * {@code items} are the new lines carrying the rate the engine resolved. */
    private Totals computeTotals(UUID invoiceId, List<LineItemInput> newItems, List<LineItemRow> existingItems,
                                 BigDecimal earlierDiscount, CheckoutRequest req, boolean canDiscount, UUID memberPatientId) {
        UUID tenantId = tenantContext.current();
        BigDecimal subtotal = BigDecimal.ZERO;
        for (LineItemInput li : newItems) subtotal = subtotal.add(li.unitPrice().multiply(BigDecimal.valueOf(li.quantity())));
        for (LineItemRow li : existingItems) subtotal = subtotal.add(li.lineTotal());

        var newDiscounts = pricing.resolveDiscounts(req.discountOrZero(), req.discountsOrEmpty(), canDiscount, subtotal.subtract(earlierDiscount));
        // FIN-031: the member's included units and member percentage ride the same ledger, reason MEMBER, with no right and no approval
        var member = membership.price(tenantId, memberPatientId, newItems, subtotal.subtract(earlierDiscount)
                .subtract(newDiscounts.stream().map(BillingPricing.DiscountInput::amount).reduce(BigDecimal.ZERO, BigDecimal::add)));
        if (!member.discounts().isEmpty()) {
            newDiscounts = new java.util.ArrayList<>(newDiscounts);
            newDiscounts.addAll(member.discounts());
        }
        BigDecimal discount = newDiscounts.stream().map(BillingPricing.DiscountInput::amount).reduce(earlierDiscount, BigDecimal::add);

        String currency = currencyFor(tenantId);
        List<com.nabd.hms.billing.tax.TaxService.InLine> in = new java.util.ArrayList<>();
        for (LineItemRow li : existingItems) {
            in.add(new com.nabd.hms.billing.tax.TaxService.InLine(li.id().toString(), com.nabd.hms.billing.tax.TaxService.minor(li.lineTotal(), currency),
                    null, li.taxRatePercent(), true, li.taxCategory(), li.taxInclusive(), li.interState(), li.sacHsn()));
        }
        int n = 0;
        for (LineItemInput li : newItems) {
            in.add(new com.nabd.hms.billing.tax.TaxService.InLine("new" + n++,
                    com.nabd.hms.billing.tax.TaxService.minor(li.unitPrice().multiply(BigDecimal.valueOf(li.quantity())), currency),
                    li.catalogueId(), li.taxRatePercent(), false, null, false, false, null));
        }
        var c = tax.compute(invoiceId, in, com.nabd.hms.billing.tax.TaxService.minor(discount, currency), req.buyerGstin());
        List<LineItemInput> rated = new java.util.ArrayList<>();
        for (int i = 0; i < newItems.size(); i++) rated.add(newItems.get(i).withTaxRate(c.meta().get(existingItems.size() + i).rate()));
        var r = c.result();
        return new Totals(money(r.subtotalMinor(), currency), discount, money(r.taxMinor(), currency), money(r.roundOffMinor(), currency),
                money(r.totalMinor(), currency), newDiscounts, rated, c, member);
    }

    private static BigDecimal money(long minor, String currency) {
        return new Money(minor, java.util.Currency.getInstance(currency)).amount();
    }

    /** FIN-018: the issue gate; null below the threshold or when this request adds no reduction (409 APPROVAL_REQUIRED otherwise). */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private UUID gate(UUID tenantId, UUID draftRef, Totals t, List<LineItemRow> existing, BigDecimal earlier, CheckoutRequest req) {
        if (t.newDiscounts().stream().allMatch(MembershipPricing::isMember) && t.items().stream().noneMatch(CheckoutService::belowList)) return null;
        UUID id = approvals.requireApproval(tenantId, draftRef, reduction(t, existing, earlier, currencyFor(tenantId)), req.discountApprovalId());
        if (id != null && draftRef == null && repo.findQueueEntryContext(tenantId, approvals.draftRef(tenantId, id)).isPresent()) {
            throw DiscountApprovalService.notUsable("This approval is for another bill."); // a counter sale cannot spend a visit's approval
        }
        return id;
    }

    /** FIN-031: the desk is told (response header, no contract change) that a member's included units ran out and the line was billed normally. */
    private static void noticeIfExhausted(MembershipPricing.Result member) {
        if (!member.exhausted()) return;
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() instanceof org.springframework.web.context.request.ServletRequestAttributes a
                && a.getResponse() != null) {
            a.getResponse().setHeader("X-Membership-Notice", "ENTITLEMENT_EXHAUSTED");
        }
    }

    private static boolean belowList(LineItemInput i) {
        return i.overriddenBy() != null && i.catalogueId() != null && i.unitPrice().compareTo(i.listUnitPrice()) < 0;
    }

    /** FIN-018: every price reduction on the bill (discount ledger + overrides below the list price, earlier checkpoints included),
     * and its share of the bill at list prices. */
    private static DiscountApprovalService.Reduction reduction(Totals t, List<LineItemRow> existing, BigDecimal earlier, String currency) {
        var asked = t.newDiscounts().stream().filter(d -> !MembershipPricing.isMember(d)).toList(); // FIN-031: a member discount needs no approval
        BigDecimal amount = asked.stream().map(BillingPricing.DiscountInput::amount).reduce(earlier, BigDecimal::add);
        BigDecimal list = BigDecimal.ZERO;
        String reason = asked.isEmpty() ? null : asked.get(0).reasonCode();
        List<String> bill = new java.util.ArrayList<>(); // S18-BUG-2/3: what the bill is, independent of its prices after overrides
        for (LineItemInput i : t.items()) {
            BigDecimal qty = BigDecimal.valueOf(i.quantity());
            list = list.add(i.listUnitPrice().multiply(qty));
            bill.add("new|" + i.chargeCode() + "|" + i.quantity() + "|" + i.listUnitPrice().stripTrailingZeros().toPlainString());
            if (belowList(i)) {
                amount = amount.add(i.listUnitPrice().subtract(i.unitPrice()).multiply(qty));
                if (reason == null) reason = i.overrideReasonCode();
            }
        }
        for (LineItemRow i : existing) {
            BigDecimal qty = BigDecimal.valueOf(i.quantity());
            BigDecimal at = i.listUnitPrice() == null ? i.unitPrice() : i.listUnitPrice();
            list = list.add(at.multiply(qty));
            bill.add("billed|" + i.id());
            if (i.overrideReasonCode() != null && i.unitPrice().compareTo(at) < 0) amount = amount.add(at.subtract(i.unitPrice()).multiply(qty));
        }
        BigDecimal percent = list.signum() == 0 ? BigDecimal.ZERO
                : amount.multiply(BigDecimal.valueOf(100)).divide(list, 2, RoundingMode.HALF_UP).min(BigDecimal.valueOf(100));
        java.util.Collections.sort(bill);
        return new DiscountApprovalService.Reduction(Money.of(amount, currency).amountMinor(), percent, currency, reason,
                Money.of(list, currency).amountMinor(), sha256(String.join("\n", bill)));
    }

    private static String sha256(String s) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * FIN-018 POST /v1/billing/discount-approvals: prices the bill exactly as checkout would (for a visit, on top of what its invoice
     * already holds) and stores the request when its reductions are above the owner's threshold. Nothing is billed.
     */
    @Transactional
    public com.nabd.hms.billing.dto.DiscountApprovals.Item requestDiscountApproval(UUID staffId, boolean canDiscount, String ip,
                                                                                    com.nabd.hms.billing.dto.DiscountApprovals.CreateRequest body) {
        UUID tenantId = tenantContext.current();
        BillingPricing.requireDiscountRight(canDiscount);
        CheckoutRequest req = body.cart();
        Optional<QueueEntryContext> ctx = repo.findQueueEntryContext(tenantId, body.invoiceDraftId());
        ConsultationTier.Context tierCtx = ctx.map(c -> tierContext(tenantId, body.invoiceDraftId(), c)).orElse(ConsultationTier.Context.NONE);
        List<LineItemInput> items = pricing.resolveLines(tenantId, req.lineItems(), tierCtx, canDiscount, false, staffId);
        Optional<InvoiceRow> existing = ctx.isPresent() ? repo.findInvoiceByQueueEntry(tenantId, body.invoiceDraftId()) : Optional.empty();
        existing.ifPresent(CheckoutService::rejectVoid);
        List<LineItemRow> existingItems = existing.map(i -> repo.findLineItems(tenantId, i.id())).orElse(List.of());
        BigDecimal earlier = existing.map(i -> repo.sumDiscounts(tenantId, i.id())).orElse(BigDecimal.ZERO);
        if (existing.isEmpty() && items.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "line-items-required", "Add at least one charge", "Add at least one charge before asking for approval.");
        }
        Totals t = computeTotals(existing.map(InvoiceRow::id).orElse(null), items, existingItems, earlier, req, canDiscount, null);
        if (t.newDiscounts().isEmpty() && t.items().stream().noneMatch(CheckoutService::belowList)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "nothing-to-approve", "Nothing to approve",
                    "This bill has no new discount or below-list price to approve.", java.util.Map.of("code", "NOTHING_TO_APPROVE"));
        }
        DiscountApprovalService.Reduction r = reduction(t, existingItems, earlier, currencyFor(tenantId));
        if (!approvals.exceeds(tenantId, r)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "approval-not-needed", "No approval needed",
                    "These discounts are within the owner's threshold; check out directly.", java.util.Map.of("code", "APPROVAL_NOT_NEEDED"));
        }
        return approvals.create(staffId, ip, body.invoiceDraftId(), existing.map(InvoiceRow::id).orElse(null), r, req);
    }

    /** FIN-030: an estimate item is billed once, for its own patient, and the line's code must be the item's code. */
    private void requireEstimateItems(List<com.nabd.hms.billing.dto.LineItemRequest> lines, UUID patientId) {
        java.util.Set<UUID> seen = new java.util.HashSet<>();
        for (var l : lines) {
            if (l.estimateItemId() == null) continue;
            var item = estimates.requireBillable(l.estimateItemId(), patientId);
            if (!seen.add(l.estimateItemId()) || !item.chargeCode().equals(l.chargeCode()) || item.quantity() != l.quantity()) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "estimate-item-mismatch", "Estimate item does not match",
                        "The line must be the estimate item's charge and quantity, billed once.", java.util.Map.of("code", "ESTIMATE_ITEM_MISMATCH"));
            }
        }
    }

    /** FIN-008: tax for a draft cart, nothing stored. Same path as checkout, so the quote is the bill. */
    @Transactional
    public com.nabd.hms.billing.dto.QuoteResponse quote(UUID staffId, boolean canDiscount, CheckoutRequest req) {
        UUID tenantId = tenantContext.current();
        if (req.discountOrZero().signum() > 0 || !req.discountsOrEmpty().isEmpty()) BillingPricing.requireDiscountRight(canDiscount);
        List<LineItemInput> items = pricing.resolveLines(tenantId, req.lineItems(), ConsultationTier.Context.NONE, canDiscount, false, staffId);
        if (items.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "line-items-required", "Add at least one charge", "Add at least one charge to get a quote.");
        }
        Totals t = computeTotals(null, items, List.of(), BigDecimal.ZERO, req, canDiscount, null);
        var res = t.computation().result();
        List<com.nabd.hms.billing.dto.QuoteResponse.Line> lines = new java.util.ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            var lr = res.lines().get(i);
            lines.add(new com.nabd.hms.billing.dto.QuoteResponse.Line(items.get(i).chargeCode(), lr.discountMinor(), lr.taxableMinor(),
                    lr.taxes().stream().map(x -> new com.nabd.hms.billing.dto.QuoteResponse.Tax(x.type(), x.ratePercent(), x.amountMinor())).toList()));
        }
        return new com.nabd.hms.billing.dto.QuoteResponse(t.computation().currency(), t.computation().documentType(), lines,
                new com.nabd.hms.billing.dto.QuoteResponse.QuoteTotals(res.subtotalMinor(), res.discountMinor(), res.taxMinor(), res.roundOffMinor(), res.totalMinor()));
    }

    /** FIN-003: one audit row per price override / free-text line and per discount (before/after). */
    private void auditPricing(UUID tenantId, UUID staffId, String ip, UUID invoiceId, List<LineItemInput> items,
                              List<BillingPricing.DiscountInput> discounts, BigDecimal earlierDiscount) {
        var changed = items.stream().filter(i -> i.overriddenBy() != null).toList();
        if (changed.isEmpty() && discounts.isEmpty()) return;
        String[] actor = actors.findActor(tenantId, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        for (LineItemInput i : changed) {
            auditService.record(tenantId, "staff", staffId, actor[0], actor[1], ip, "billing.price_overridden", "invoice", invoiceId,
                    java.util.Map.of("chargeCode", i.chargeCode(), "unitPrice", i.listUnitPrice()),
                    java.util.Map.of("chargeCode", i.chargeCode(), "unitPrice", i.unitPrice(), "tier", i.tier(),
                            "reasonCode", i.overrideReasonCode() == null ? "" : i.overrideReasonCode()));
        }
        BigDecimal running = earlierDiscount;
        for (var d : discounts) {
            auditService.record(tenantId, "staff", staffId, actor[0], actor[1], ip, "billing.discount_applied", "invoice", invoiceId,
                    java.util.Map.of("discount", running),
                    java.util.Map.of("discount", running.add(d.amount()), "kind", d.kind(), "value", d.value(), "reasonCode", d.reasonCode()));
            running = running.add(d.amount());
        }
    }

    private static void rejectVoid(InvoiceRow invoice) {
        if ("void".equals(invoice.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "invoice-void", "Invoice is void",
                    "This invoice was voided; it can't take payments or more charges.");
        }
    }

    @Transactional
    public InvoiceResponse recordPayment(UUID tenantId, UUID invoiceId, UUID staffId, PaymentRequest req) {
        return recordPayment(tenantId, invoiceId, staffId, req, null);
    }

    /**
     * FIN-001: the invoice row is locked first, so two cashiers queue up and each sees the other's payment. The
     * amount is checked against the locked balance, the payment row is inserted, and paid + status are re-derived
     * from the payment rows in the same transaction. A repeated Idempotency-Key returns the invoice unchanged.
     */
    @Transactional
    public InvoiceResponse recordPayment(UUID tenantId, UUID invoiceId, UUID staffId, PaymentRequest req, String idempotencyKey) {
        tenantContext.set(tenantId); // the baselined call site (TenancyRulesTest); recordPaymentWithId runs inside a bound tenant
        return recordPaymentWithId(tenantId, invoiceId, staffId, req, idempotencyKey).invoice();
    }

    /** The invoice after the payment and the id of the payment row just inserted (null when an Idempotency-Key replay inserted none). */
    public record Recorded(InvoiceResponse invoice, UUID paymentId) {
    }

    @Transactional
    public Recorded recordPaymentWithId(UUID tenantId, UUID invoiceId, UUID staffId, PaymentRequest req, String idempotencyKey) {
        dayClose.requireTodayOpen(tenantId);
        InvoiceRow invoice = repo.lockInvoice(tenantId, invoiceId).orElseThrow(ApiException::notFound);
        if (idempotencyKey != null) {
            Optional<UUID> prior = repo.findInvoiceByPaymentKey(tenantId, idempotencyKey);
            if (prior.isPresent()) {
                if (!prior.get().equals(invoiceId)) {
                    throw new ApiException(HttpStatus.CONFLICT, "idempotency-key-reused", "Idempotency key reused",
                            "That Idempotency-Key was already used for a different invoice.");
                }
                return new Recorded(toInvoiceResponse(tenantId, invoice), null);
            }
        }
        if (InvoiceStatus.CLOSED.contains(invoice.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "invoice-not-payable", "Invoice can't take payments",
                    "This invoice is " + invoice.status() + "; it can't take payments.");
        }
        BigDecimal balance = invoice.due().subtract(invoice.paid()); // FIN-036: the patient's balance; the payer's share is not the desk's to collect
        if (req.amount().compareTo(balance) > 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "overpayment", "Payment is more than the balance",
                    "The balance due is " + balance.toPlainString() + "; a payment can't be more than that.",
                    java.util.Map.of("balance", balance));
        }
        String reference = req.reference() == null || req.reference().isBlank() ? null : req.reference().trim();
        UUID paymentId = repo.insertPayment(tenantId, invoiceId, req.method(), req.amount(), staffId, reference, idempotencyKey,
                series.allocate(SeriesAllocator.Kind.RECEIPT).formatted());
        paymentActedBy.stamp(tenantId, paymentId, invoice.patientId(), req); // IDC-011
        BigDecimal newPaid = repo.sumPayments(tenantId, invoiceId);
        String newStatus = InvoiceStatus.derive(invoice.status(), invoice.due(), newPaid);
        repo.syncInvoicePaid(tenantId, invoiceId, newStatus);
        BigDecimal newBalance = invoice.due().subtract(newPaid);

        String[] actor = actors.findActor(tenantId, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        auditService.record(tenantId, "staff", staffId, actor[0], actor[1], null, "billing.payment_recorded", "invoice", invoiceId,
                java.util.Map.of("paid", invoice.paid(), "status", invoice.status()),
                java.util.Map.of("paymentId", paymentId, "method", req.method(), "amount", req.amount(), "paid", newPaid, "status", newStatus));
        String currency = currencyFor(tenantId);
        eventPublisher.publish(tenantId, com.nabd.hms.common.DomainEventType.PAYMENT_RECORDED, paymentId, java.util.Map.of(
                "invoiceId", invoiceId, "paymentId", paymentId, "method", req.method(),
                "amountMinor", Money.of(req.amount(), currency).amountMinor(), "currency", currency,
                "balanceMinor", Money.of(newBalance, currency).amountMinor(), "status", newStatus));
        if ("paid".equals(newStatus) && !"paid".equals(invoice.status())) {
            eventPublisher.publish(tenantId, com.nabd.hms.common.DomainEventType.INVOICE_PAID, invoiceId, java.util.Map.of(
                    "invoiceId", invoiceId, "totalMinor", Money.of(invoice.total(), currency).amountMinor(), "currency", currency,
                    "status", "paid"));
        }
        log.info("payment recorded on invoice {} by {}: {} {} (tenant {})", invoiceId, staffId, req.amount(), req.method(), tenantId);
        return new Recorded(toInvoiceResponse(tenantId, repo.findInvoice(tenantId, invoiceId).orElseThrow()), paymentId);
    }

    /**
     * PHA-011: voids an invoice that has taken no money and puts its pharmacy stock back, in one transaction
     * with an immutable 'restock' movement per item and an audit event. An invoice with payments is a refund /
     * credit-note case (no such flow exists yet), so it is refused rather than silently voided.
     */
    @Transactional
    public InvoiceResponse voidInvoice(UUID tenantId, UUID invoiceId, UUID staffId, String ipAddress, VoidInvoiceRequest req) {
        tenantContext.set(tenantId);
        dayClose.requireTodayOpen(tenantId);
        var inv = repo.lockInvoiceForVoid(tenantId, invoiceId).orElseThrow(ApiException::notFound);
        if ("void".equals(inv.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "invoice-already-void", "Invoice already void", "This invoice has already been voided.");
        }
        if (inv.paid().signum() > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "invoice-has-payments", "Invoice has payments",
                    "Payments were taken on this invoice, so it can't be voided. Refund the payments first.");
        }
        payerSplit.requireNoPayerPayments(tenantId, invoiceId); // FIN-036
        String reason = req.reason().trim();
        if (reason.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "reason-required", "Reason required", "A reason is required to void an invoice.");
        }
        List<Object[]> restored = repo.restockInvoiceLines(tenantId, invoiceId, staffId, "Invoice " + inv.invoiceNumber() + " voided: " + reason);
        repo.registerVoids(invoiceId, staffId, reason);
        repo.markInvoiceVoid(tenantId, invoiceId, staffId, reason);
        membership.release(tenantId, invoiceId); // FIN-031: included units used on this bill are back
        String[] actor = actors.findActor(tenantId, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        java.util.Map<String, Object> after = new java.util.LinkedHashMap<>();
        after.put("status", "void");
        after.put("invoiceNumber", inv.invoiceNumber());
        after.put("reason", reason);
        after.put("restocked", restored.stream().map(r -> java.util.Map.of("code", r[0], "quantity", r[1])).toList());
        auditService.record(tenantId, "staff", staffId, actor[0], actor[1], ipAddress, "billing.invoice_voided", "invoice",
                invoiceId, java.util.Map.of("status", inv.status()), after);
        return toInvoiceResponse(tenantId, repo.findInvoice(tenantId, invoiceId).orElseThrow());
    }

    @Transactional
    public java.util.List<Long> invoiceChangeSeq(UUID invoiceId) {
        return repo.changeSeq(tenantContext.current(), invoiceId);
    }

    @Transactional
    public InvoiceResponse getInvoice(UUID tenantId, UUID invoiceId) {
        tenantContext.set(tenantId);
        return toInvoiceResponse(tenantId, repo.findInvoice(tenantId, invoiceId).orElseThrow(ApiException::notFound));
    }

    private InvoiceResponse toInvoiceResponse(UUID tenantId, InvoiceRow row) {
        var stored = tax.storedTaxes(row.id());
        List<LineItemResponse> lineItems = repo.findLineItems(tenantId, row.id()).stream()
                .map(li -> {
                    var parts = stored.getOrDefault(li.id(), List.of());
                    return new LineItemResponse(li.chargeCode(), li.chargeName(), li.category(), li.quantity(),
                        li.unitPrice(), li.taxRatePercent(), li.lineTotal(), li.listUnitPrice(), li.tier(), li.overrideReasonCode(),
                        li.taxableMinor(),
                        parts.stream().map(p -> new LineItemResponse.TaxPart(p.type(), p.ratePercent(), p.amountMinor())).toList(), li.id());
                })
                .toList();
        String[] docMeta = tax.documentMeta(row.id());
        List<PaymentResponse> payments = repo.findPayments(tenantId, row.id()).stream()
                .map(p -> new PaymentResponse(p.id(), p.method(), p.amount(), p.recordedAt(), p.idempotencyKey()))
                .toList();
        String patientName = row.patientId() == null ? "Walk-in customer"
                : repo.findPatientName(tenantId, row.patientId()).orElse("Unknown patient");
        String doctorName = row.doctorId() == null ? "—"
                : repo.findStaffName(tenantId, row.doctorId()).orElse("Unknown doctor");
        return new InvoiceResponse(row.id(), row.invoiceNumber(), row.queueEntryId(), row.patientId(), patientName,
                row.doctorId(), doctorName, currencyFor(tenantId), row.subtotal(), row.discount(), row.tax(),
                row.roundOff(), row.total(), row.paid(), row.due().subtract(row.paid()), row.status(),
                lineItems, payments, row.createdAt(),
                com.nabd.hms.billing.tax.TaxService.BILL_OF_SUPPLY.equals(docMeta[0]) ? "Bill of Supply" : "Invoice", docMeta[1],
                row.payerShare().signum() == 0 ? null : payerSplit.view(tenantId, row.id()));
    }

    private ChargeResponse toChargeResponse(ChargeRow c) {
        return new ChargeResponse(c.id(), c.code(), c.name(), c.category(), c.baseAmount(), c.followUpAmount(), c.taxRatePercent(), c.stockQty(), c.isRx());
    }

    private void requireOtcAvailable(UUID tenantId) {
        if ("external".equals(repo.findPharmacyMode(tenantId).orElse("external"))) {
            throw new ApiException(HttpStatus.CONFLICT, "otc-not-available", "Counter sales not available",
                    "Counter sales aren't available while the pharmacy is external. Switch the pharmacy mode to Hybrid or In-house in Clinic Setup.");
        }
    }

    private String currencyFor(UUID tenantId) {
        return regions.region(repo.findTenantRegion(tenantId).orElse("IN")).currency();
    }
}

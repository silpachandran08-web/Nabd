package com.nabd.hms.billing;

import com.nabd.hms.billing.document.EstimatePdf;
import com.nabd.hms.billing.dto.CheckoutRequest;
import com.nabd.hms.billing.dto.EstimateDtos.ApproveRequest;
import com.nabd.hms.billing.dto.EstimateDtos.ApproveResponse;
import com.nabd.hms.billing.dto.EstimateDtos.CheckoutItem;
import com.nabd.hms.billing.dto.EstimateDtos.Estimate;
import com.nabd.hms.billing.dto.EstimateDtos.Item;
import com.nabd.hms.billing.dto.EstimateDtos.LineRequest;
import com.nabd.hms.billing.dto.EstimateDtos.SendResponse;
import com.nabd.hms.billing.dto.EstimateDtos.Tax;
import com.nabd.hms.billing.dto.LineItemRequest;
import com.nabd.hms.billing.dto.QuoteResponse;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.patient.api.SecureDocumentLinks;
import com.nabd.hms.queue.api.TreatmentRequests;
import com.nabd.hms.shared.FileStore;
import com.nabd.hms.shared.money.Money;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * FIN-030: a priced treatment plan (estimate) the patient approves on WhatsApp. Pricing is the checkout quote, so an estimate
 * line is the bill line. An approved estimate never changes: an edit is a new version. Staff calls take the tenant from the token;
 * the patient approval comes from the Edge through {@link InternalEstimateController} (TenantScope).
 * shortcut: expiry is read from valid_until at the moment of use (no sweeper), upgrade when a report needs the stored 'expired' status.
 */
@Service
public class EstimateService {

    static final int DEFAULT_VALID_DAYS = 30;

    private final EstimateRepository repo;
    private final CheckoutService checkout;
    private final CheckoutRepository catalogue;
    private final TenantContext tenantContext;
    private final TenantScope tenantScope;
    private final ClinicClock clock;
    private final FileStore files;
    private final SecureDocumentLinks links;
    private final NotificationPort notifications;
    private final TreatmentRequests treatmentRequests;
    private final PatientRefs patientRefs;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final JdbcTemplate jdbc;

    EstimateService(EstimateRepository repo, CheckoutService checkout, CheckoutRepository catalogue, TenantContext tenantContext,
                    TenantScope tenantScope, ClinicClock clock, FileStore files, SecureDocumentLinks links, NotificationPort notifications,
                    TreatmentRequests treatmentRequests, PatientRefs patientRefs, EventPublisher events, AuditService audit,
                    ActorDirectory actors, JdbcTemplate jdbc) {
        this.repo = repo;
        this.checkout = checkout;
        this.catalogue = catalogue;
        this.tenantContext = tenantContext;
        this.tenantScope = tenantScope;
        this.clock = clock;
        this.files = files;
        this.links = links;
        this.notifications = notifications;
        this.treatmentRequests = treatmentRequests;
        this.patientRefs = patientRefs;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
        this.jdbc = jdbc;
    }

    // ---------------------------------------------------------------- staff

    @Transactional
    public Estimate create(UUID staffId, String ip, UUID patientId, UUID visitId, List<LineRequest> lines, Integer validDays) {
        UUID tenant = tenantContext.current();
        requirePatient(patientId);
        UUID id = insertVersion(tenant, staffId, repo.nextNumber(tenant), 1, patientId, visitId, lines, validDays);
        record(tenant, staffId, ip, "billing.estimate_created", id, null);
        return view(id);
    }

    /** An edit: the old version is left exactly as it was (superseded only while it was still a draft, sent or expired). */
    @Transactional
    public Estimate newVersion(UUID staffId, String ip, UUID id, List<LineRequest> lines, Integer validDays) {
        UUID tenant = tenantContext.current();
        EstimateRepository.Row old = repo.lock(id).orElseThrow(ApiException::notFound);
        requireLatest(old);
        if ("converted".equals(old.status())) {
            throw conflict("estimate-converted", "ESTIMATE_CONVERTED", "Already billed", "Every approved item of this estimate is on a bill. Make a new estimate instead.");
        }
        UUID next = insertVersion(tenant, staffId, old.number(), old.version() + 1, old.patientId(), old.visitId(), lines, validDays);
        supersede(old);
        record(tenant, staffId, ip, "billing.estimate_versioned", next, Map.of("fromVersion", old.version()));
        return view(next);
    }

    /** The desk re-issues a lapsed (or unsent) estimate: same number, next version, fresh validity, current prices. */
    @Transactional
    public Estimate reissue(UUID staffId, String ip, UUID id, Integer validDays) {
        UUID tenant = tenantContext.current();
        EstimateRepository.Row old = repo.lock(id).orElseThrow(ApiException::notFound);
        requireLatest(old);
        if (!isExpired(tenant, old) && !"draft".equals(old.status())) {
            throw conflict("estimate-not-expired", "ESTIMATE_NOT_EXPIRED", "Not expired", "Only an expired estimate can be re-issued; to change a live one, edit it.");
        }
        List<LineRequest> lines = repo.items(old.id()).stream().map(i -> new LineRequest(i.chargeCode(), i.quantity())).toList();
        UUID next = insertVersion(tenant, staffId, old.number(), old.version() + 1, old.patientId(), old.visitId(), lines, validDays);
        supersede(old);
        record(tenant, staffId, ip, "billing.estimate_reissued", next, Map.of("fromVersion", old.version()));
        return view(next);
    }

    @Transactional
    public SendResponse send(UUID staffId, String ip, UUID id) {
        UUID tenant = tenantContext.current();
        EstimateRepository.Row e = repo.lock(id).orElseThrow(ApiException::notFound);
        if (!Set.of("draft", "sent").contains(e.status())) {
            throw conflict("estimate-not-sendable", "ESTIMATE_NOT_SENDABLE", "Cannot send", "Only a draft or sent estimate can be sent; it is " + e.status() + ".");
        }
        if (isExpired(tenant, e)) {
            throw new ApiException(HttpStatus.GONE, "estimate-expired", "Estimate expired", "This estimate has expired. Re-issue it first.", Map.of("code", "ESTIMATE_EXPIRED"));
        }
        byte[] pdf = EstimatePdf.render(pdfLines(e, repo.items(e.id())));
        UUID fileId = files.storeGenerated(staffId, "estimate", "application/pdf", pdf, e.patientId(), e.visitId());
        SecureDocumentLinks.CardLink link = links.issueFileLink(staffId, fileId, e.patientId())
                .orElseThrow(() -> noChannel());
        NotificationOutcome out = notifications.request(new NotificationRequest(NotificationPurpose.ESTIMATE_READY, "estimate", e.id(), e.patientId(),
                null, null, List.of(link.firstName(), e.number(), link.url()), null, null, null, "estimate-ready:" + e.id() + ":" + fileId));
        if ("BLOCKED".equals(out.status())) { // the throw undoes the file and the link too
            throw noChannel();
        }
        repo.markSent(e.id(), fileId, link.linkId());
        record(tenant, staffId, ip, "billing.estimate_sent", e.id(), null);
        return new SendResponse(link.linkId());
    }

    @Transactional(readOnly = true)
    public Estimate get(UUID id) {
        return view(id);
    }

    @Transactional(readOnly = true)
    public List<Estimate> forPatient(UUID patientId) {
        return repo.forPatient(patientId).stream().map(r -> toDto(tenantContext.current(), r)).toList();
    }

    /** Checkout: the patient's approved items not yet on a bill, at the estimate price. */
    @Transactional(readOnly = true)
    public List<CheckoutItem> checkoutItems(UUID patientId) {
        return repo.openApprovedItems(patientId);
    }

    /** The same, for the patient of a queue entry. */
    @Transactional(readOnly = true)
    public List<CheckoutItem> checkoutItemsForEntry(UUID queueEntryId) {
        UUID patientId = catalogue.findQueueEntryContext(tenantContext.current(), queueEntryId).orElseThrow(ApiException::notFound).patientId();
        return repo.openApprovedItems(patientId);
    }

    // ---------------------------------------------------------------- patient (Edge)

    /** The patient approves items of the newest version of an estimate number. Atomic: items, requests, status, event and audit commit together. */
    public ApproveResponse approve(UUID tenant, String number, ApproveRequest req) {
        return tenantScope.run(tenant, () -> {
            EstimateRepository.Row latest = repo.latestByNumber(number).orElseThrow(ApiException::notFound);
            Set<UUID> household = patientRefs.household(req.phoneHash()).stream()
                    .map(m -> patientRefs.patientIdFor(m.patientRef()).orElse(null)).filter(Objects::nonNull).collect(Collectors.toSet());
            if (!household.contains(latest.patientId())) throw ApiException.notFound(); // never tell a stranger the number exists
            EstimateRepository.Row e = repo.lock(latest.id()).orElseThrow(ApiException::notFound);
            if (Set.of("approved", "partially_approved", "converted").contains(e.status())) {
                throw conflict("already-approved", "ALREADY_APPROVED", "Already approved", "This estimate was already approved.");
            }
            if ("draft".equals(e.status()) || "superseded".equals(e.status())) {
                throw conflict("estimate-not-open", "ESTIMATE_NOT_OPEN", "Not open for approval", "This estimate is not open for approval.");
            }
            if (isExpired(tenant, e)) {
                throw new ApiException(HttpStatus.GONE, "estimate-expired", "Estimate expired", "This estimate has expired. Ask the clinic to re-issue it.", Map.of("code", "ESTIMATE_EXPIRED"));
            }
            List<Item> items = repo.items(e.id());
            Set<Integer> wanted = req.positions() == null || req.positions().isEmpty()
                    ? items.stream().map(Item::position).collect(Collectors.toSet()) : Set.copyOf(req.positions());
            Set<Integer> known = items.stream().map(Item::position).collect(Collectors.toSet());
            if (!known.containsAll(wanted)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "unknown-item", "Unknown item", "That item number is not on this estimate.", Map.of("code", "UNKNOWN_ITEM"));
            }
            List<UUID> requestIds = new ArrayList<>();
            for (Item i : items) {
                if (!wanted.contains(i.position())) continue;
                UUID requestId = treatmentRequests.open(e.patientId(), i.id(), i.chargeCode());
                repo.approveItem(i.id(), requestId);
                requestIds.add(requestId);
            }
            repo.markApproved(e.id(), requestIds.size() == items.size() ? "approved" : "partially_approved");
            events.publish(tenant, DomainEventType.ESTIMATE_APPROVED, e.id(),
                    Map.of("estimateId", e.id(), "patientId", e.patientId(), "approvedItemCount", requestIds.size()));
            audit.record(tenant, "system", null, "patient via edge", "patient", null, "billing.estimate_approved", "estimate", e.id(), null,
                    Map.of("number", e.number(), "version", e.version(), "approvedItemCount", requestIds.size()));
            return new ApproveResponse(repo.find(e.id()).orElseThrow().approvedAt(), requestIds);
        });
    }

    // ---------------------------------------------------------------- internals

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private UUID insertVersion(UUID tenant, UUID staffId, String number, int version, UUID patientId, UUID visitId, List<LineRequest> lines, Integer validDays) {
        Map<String, CheckoutModels.PharmacyChargeRow> heads = catalogue.findCatalogueCharges(tenant, lines.stream().map(LineRequest::chargeCode).distinct().toList());
        for (LineRequest l : lines) {
            var c = heads.get(l.chargeCode());
            if (c == null || !c.active()) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "unknown-charge", "Unknown charge",
                        "'" + l.chargeCode() + "' is not an active charge in the price list.", Map.of("code", "UNKNOWN_CHARGE"));
            }
        }
        QuoteResponse quote = checkout.quote(staffId, false, new CheckoutRequest(
                lines.stream().map(l -> new LineItemRequest(l.chargeCode(), null, null, l.quantity(), null, null)).toList(), null));
        long net = 0, taxSum = 0;
        List<long[]> money = new ArrayList<>();
        for (QuoteResponse.Line q : quote.lines()) {
            long tax = q.taxes().stream().mapToLong(QuoteResponse.Tax::amountMinor).sum();
            money.add(new long[]{q.taxableMinor(), tax});
            net += q.taxableMinor();
            taxSum += tax;
        }
        LocalDate validUntil = clock.today(tenant).plusDays(validDays == null ? DEFAULT_VALID_DAYS : validDays);
        UUID id = repo.insert(tenant, number, version, patientId, visitId, quote.currency(), net, taxSum, net + taxSum, validUntil, staffId);
        for (int i = 0; i < lines.size(); i++) {
            LineRequest l = lines.get(i);
            List<Tax> taxes = quote.lines().get(i).taxes().stream().map(t -> new Tax(t.type(), t.rate(), t.amountMinor())).toList();
            repo.insertItem(tenant, id, i + 1, l.chargeCode(), heads.get(l.chargeCode()).name(), l.quantity(), money.get(i)[0], taxes, money.get(i)[1],
                    money.get(i)[0] + money.get(i)[1]);
        }
        return id;
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private void supersede(EstimateRepository.Row old) {
        if (Set.of("draft", "sent", "expired").contains(old.status())) repo.setStatus(old.id(), "superseded");
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private void requireLatest(EstimateRepository.Row e) {
        if (repo.latestByNumber(e.number()).map(EstimateRepository.Row::version).orElse(e.version()) != e.version()) {
            throw conflict("estimate-superseded", "ESTIMATE_SUPERSEDED", "Newer version exists", "This version was replaced by a newer one.");
        }
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private boolean isExpired(UUID tenant, EstimateRepository.Row e) {
        return "expired".equals(e.status()) || (Set.of("draft", "sent").contains(e.status()) && e.validUntil().isBefore(clock.today(tenant)));
    }

    private void requirePatient(UUID patientId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM patients WHERE id = ?", Integer.class, patientId);
        if (n == null || n == 0) throw ApiException.notFound("Patient not found.");
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private Estimate view(UUID id) {
        return toDto(tenantContext.current(), repo.find(id).orElseThrow(ApiException::notFound));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private Estimate toDto(UUID tenant, EstimateRepository.Row r) {
        return new Estimate(r.id(), r.number(), r.version(), r.patientId(), r.visitId(), r.status(), r.currency(), r.subtotalMinor(), r.taxMinor(),
                r.totalMinor(), r.validUntil(), isExpired(tenant, r), r.sentAt(), r.approvedAt(), repo.items(r.id()));
    }

    private void record(UUID tenant, UUID staffId, String ip, String action, UUID id, Map<String, Object> after) {
        String[] actor = actors.findActor(tenant, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenant, "staff", staffId, actor[0], actor[1], ip, action, "estimate", id, null, after);
    }

    private static ApiException conflict(String slug, String code, String title, String detail) {
        return new ApiException(HttpStatus.CONFLICT, slug, title, detail, Map.of("code", code));
    }

    private static ApiException noChannel() {
        return conflict("no-consented-channel", "NO_CONSENTED_CHANNEL", "No way to reach the patient",
                "The patient has no phone or has not agreed to messages, so the estimate cannot be sent.");
    }

    /** The PDF: number, version, per-item price and tax, totals, validity and how to approve. */
    private List<String> pdfLines(EstimateRepository.Row e, List<Item> items) {
        Currency cur = Currency.getInstance(e.currency());
        List<String> out = new ArrayList<>();
        out.add("ESTIMATE " + e.number() + (e.version() > 1 ? " (version " + e.version() + ")" : ""));
        out.add("Valid until " + e.validUntil());
        out.add("");
        out.add("No  Item                          Qty        Price          Tax        Total");
        for (Item i : items) {
            out.add("%-3d %-28.28s %4d %12s %12s %12s".formatted(i.position(), i.description(), i.quantity(), amt(i.netMinor(), cur), amt(i.taxMinor(), cur), amt(i.totalMinor(), cur)));
            for (Tax t : i.taxes()) {
                out.add("      " + t.type() + " " + t.rate().stripTrailingZeros().toPlainString() + "%: " + amt(t.amountMinor(), cur));
            }
        }
        out.add("");
        out.add("Subtotal " + e.currency() + " " + amt(e.subtotalMinor(), cur));
        out.add("Tax      " + e.currency() + " " + amt(e.taxMinor(), cur));
        out.add("Total    " + e.currency() + " " + amt(e.totalMinor(), cur));
        out.add("");
        out.add("To approve, reply on WhatsApp: APPROVE " + e.number() + " followed by the item numbers (for all items, just APPROVE " + e.number() + ").");
        return out;
    }

    private static String amt(long minor, Currency c) {
        return new Money(minor, c).amount().toPlainString();
    }
}

package com.nabd.hms.insurance.internal;

import com.nabd.hms.billing.api.PayerLedger;
import com.nabd.hms.billing.api.PayerLedger.PayerInvoice;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.insurance.api.ApprovedPreauthSource;
import com.nabd.hms.insurance.api.ClaimSubmissionGateway;
import com.nabd.hms.insurance.internal.ClaimRepository.ClaimRow;
import com.nabd.hms.insurance.internal.InsuranceRepository.PayerRow;
import com.nabd.hms.insurance.web.ClaimDtos.Buckets;
import com.nabd.hms.insurance.web.ClaimDtos.ClaimDeduction;
import com.nabd.hms.insurance.web.ClaimDtos.ClaimDetail;
import com.nabd.hms.insurance.web.ClaimDtos.ClaimEvent;
import com.nabd.hms.insurance.web.ClaimDtos.ClaimLine;
import com.nabd.hms.insurance.web.ClaimDtos.ClaimList;
import com.nabd.hms.insurance.web.ClaimDtos.ClaimRequest;
import com.nabd.hms.insurance.web.ClaimDtos.ClaimSummary;
import com.nabd.hms.insurance.web.ClaimDtos.DeductionRequest;
import com.nabd.hms.insurance.web.ClaimDtos.PayerReceivable;
import com.nabd.hms.insurance.web.ClaimDtos.Receivables;
import com.nabd.hms.insurance.web.ClaimDtos.RejectionRequest;
import com.nabd.hms.insurance.web.ClaimDtos.SettlementRequest;
import com.nabd.hms.shared.FileStore;
import com.nabd.hms.shared.money.Money;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * FIN-038: cashless claims. A claim is the invoice's payer share, sent once through the market's {@link ClaimSubmissionGateway} and
 * tracked to settlement. The partner is never called inside a database transaction (submit, sync and reply run in three steps: claim a
 * row, call the partner, record the outcome); everything that moves money runs in one transaction under the claim's row lock.
 * Zero double-settlement: a remittance is keyed by the insurer's reference (claim_settlements unique per claim and reference), the
 * claim row is locked while it is posted, paid + deducted can never exceed claimed (a CHECK as well), and the payment itself goes
 * through billing's payer ledger, which refuses more than the payer share. Statuses that need an insurer decision (approved, rejected)
 * are set only from a partner update or a notice carrying its own reference.
 */
@Service
public class ClaimService {

    /** Statuses of a claim the insurer has been sent and has not closed: a remittance or a notice can still arrive. */
    private static final Set<String> OPEN = Set.of("submitted", "under_review", "queried", "approved", "partially_paid", "resubmitted");
    /** Partner statuses that may move an open claim (settled, rejected and the paid states come only from remittances / notices). */
    private static final Set<String> PARTNER_STATUSES = Set.of("under_review", "queried", "approved");
    private static final Set<String> CLOSED_INVOICE = Set.of("void", "cancelled", "refunded");

    private final ClaimRepository repo;
    private final InsuranceRepository payers;
    private final TenantContext tenantContext;
    private final PayerLedger ledger;
    private final List<ClaimSubmissionGateway> gateways;
    private final ObjectProvider<ApprovedPreauthSource> preauths;
    private final FileStore files;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final TransactionTemplate tx;

    ClaimService(ClaimRepository repo, InsuranceRepository payers, TenantContext tenantContext, PayerLedger ledger, List<ClaimSubmissionGateway> gateways,
                 ObjectProvider<ApprovedPreauthSource> preauths, FileStore files, ClinicClock clock, AuditService audit, ActorDirectory actors,
                 EventPublisher events, PlatformTransactionManager txManager) {
        this.repo = repo;
        this.payers = payers;
        this.tenantContext = tenantContext;
        this.ledger = ledger;
        this.gateways = gateways;
        this.preauths = preauths;
        this.files = files;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.tx = new TransactionTemplate(txManager);
    }

    // ---------------------------------------------------------------- submit

    record Prepared(UUID claimId, UUID tenantId, ClaimSubmissionGateway gateway, ClaimSubmissionGateway.Submission submission, String status, ClaimDetail done) {
    }

    /** Creates the claim (or resumes a draft / scrub_failed one of the same invoice and payer) and sends it. 409 CLAIM_EXISTS, 422 PAYER_SHARE_ZERO. */
    public ClaimDetail submit(UUID staffId, String ip, ClaimRequest req) {
        Prepared p = tx.execute(s -> prepare(staffId, req));
        if (p.done() != null) return p.done();
        String failure = null;
        ClaimSubmissionGateway.Submitted sent = null;
        try {
            sent = p.gateway().submit(p.submission());
        } catch (ClaimSubmissionGateway.Refused r) {
            failure = trim(r.getMessage(), 500);
        } catch (RuntimeException e) { // unavailable: the draft stays, the same request can be repeated (the partner dedupes on the claim id)
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "claim-partner-unavailable", "Claims partner unavailable",
                    "The claim could not be sent right now. Nothing was lost: try again in a few minutes.", Map.of("code", "CLAIM_PARTNER_UNAVAILABLE"));
        }
        String externalRef = sent == null ? null : sent.externalRef();
        String fail = failure;
        return tx.execute(s -> {
            ClaimRow c = repo.find(p.tenantId(), p.claimId(), true).orElseThrow(ApiException::notFound);
            if (!c.status().equals(p.status())) return detail(p.tenantId(), c, false); // a concurrent repeat already recorded the outcome
            String to = fail == null ? "submitted" : "scrub_failed";
            repo.setSubmission(p.tenantId(), c.id(), to, externalRef, fail, fail == null ? clock.now() : null, p.status());
            repo.insertEvent(p.tenantId(), c.id(), "submitted", c.status(), to, fail, null, staffId);
            record(p.tenantId(), staffId, ip, fail == null ? "insurance.claim_submitted" : "insurance.claim_scrub_failed", c.id(), Map.of("status", c.status()),
                    Map.of("status", to, "claimedMinor", c.claimedMinor(), "externalRef", externalRef == null ? "" : externalRef));
            if (fail == null) {
                events.publish(p.tenantId(), DomainEventType.INSURANCE_CLAIM_SUBMITTED, c.id(), Map.of("claimId", c.id(), "payerId", c.payerId()));
            }
            return detail(p.tenantId(), repo.find(p.tenantId(), c.id(), false).orElseThrow(), false);
        });
    }

    /** Runs inside submit's first transaction (never alone). */
    @Transactional(propagation = Propagation.MANDATORY)
    Prepared prepare(UUID staffId, ClaimRequest req) {
        UUID tenantId = tenantContext.current();
        PayerInvoice inv = ledger.payerInvoice(tenantId, req.invoiceId()).orElseThrow(() -> ApiException.notFound("Invoice not found."));
        if (inv.payerId() == null || inv.payerShare().signum() <= 0) {
            throw unprocessable("payer-share-zero", "PAYER_SHARE_ZERO", "Nothing to claim", "This bill has no insurer share, so there is nothing to claim.");
        }
        if (CLOSED_INVOICE.contains(inv.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "invoice-not-claimable", "Invoice is closed", "This invoice is " + inv.status() + "; it cannot be claimed.");
        }
        ClaimRow existing = repo.findByInvoicePayer(tenantId, inv.invoiceId(), inv.payerId()).orElse(null);
        if (existing != null && !Set.of("draft", "scrub_failed").contains(existing.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "claim-exists", "Claim already sent", "This bill already has a claim to this insurer.",
                    Map.of("code", "CLAIM_EXISTS", "claimId", existing.id()));
        }
        PayerRow payer = payers.findPayer(tenantId, inv.payerId()).orElseThrow(() -> ApiException.notFound("Payer not found."));
        ClaimSubmissionGateway gateway = gateways.stream().filter(g -> g.jurisdiction().equalsIgnoreCase(payer.jurisdiction())).findFirst()
                .orElseThrow(() -> unprocessable("claim-adapter-unavailable", "CLAIM_ADAPTER_UNAVAILABLE", "Claims not connected",
                        "Claims are not connected for this insurer's market yet. Ask Nabd support."));
        String payerIdentifier = gateway.payerIdentifier(payer.identifiers()).orElseThrow(() -> unprocessable("payer-identifier-missing", "PAYER_IDENTIFIER_MISSING",
                "Insurer id missing", "This insurer has no id for the claims partner. Add it to the payer before claiming."));
        String preauthRef = null;
        if (req.preauthId() != null) {
            ApprovedPreauthSource src = preauths.getIfAvailable();
            if (src == null) {
                throw unprocessable("preauth-unverifiable", "PREAUTH_UNVERIFIABLE", "Pre-authorisation cannot be checked",
                        "Pre-authorisations are not available for this clinic yet, so a claim cannot name one.");
            }
            ApprovedPreauthSource.Approved a = src.approved(tenantId, req.preauthId()).orElseThrow(() -> unprocessable("preauth-not-approved", "PREAUTH_NOT_APPROVED",
                    "Pre-authorisation not approved", "That pre-authorisation is not approved."));
            if (!a.payerId().equals(inv.payerId())) {
                throw unprocessable("preauth-payer-mismatch", "PREAUTH_PAYER_MISMATCH", "Wrong insurer", "That pre-authorisation is with a different insurer than this bill.");
            }
            if (!a.patientId().equals(inv.patientId()) || !a.currency().equalsIgnoreCase(inv.currency())) {
                throw unprocessable("preauth-patient-mismatch", "PREAUTH_PATIENT_MISMATCH", "Wrong patient", "That pre-authorisation is for a different patient or currency than this bill.");
            }
            preauthRef = a.externalRef();
        }
        List<UUID> docs = req.documentIds() == null ? List.of() : List.copyOf(new LinkedHashSet<>(req.documentIds()));
        for (UUID d : docs) {
            if (files.info(d).isEmpty()) {
                throw unprocessable("document-unknown", "DOCUMENT_UNKNOWN", "Unknown document", "One of the documents is not a file of this clinic.");
            }
        }
        long claimed = Money.of(inv.payerShare(), inv.currency()).amountMinor();
        UUID claimId;
        String status;
        if (existing == null) {
            try {
                claimId = repo.insert(tenantId, inv.invoiceId(), inv.patientId(), req.preauthId(), inv.payerId(), payer.jurisdiction(), claimed, inv.currency(), docs, staffId);
            } catch (DuplicateKeyException e) { // the unique (invoice, payer): a concurrent first submit won
                throw new ApiException(HttpStatus.CONFLICT, "claim-exists", "Claim already sent", "This bill already has a claim to this insurer.", Map.of("code", "CLAIM_EXISTS"));
            }
            status = "draft";
        } else {
            claimId = existing.id();
            status = existing.status();
        }
        List<ClaimRepository.LineRow> lines = ledger.payerLines(tenantId, inv.invoiceId()).stream()
                .map(l -> new ClaimRepository.LineRow(null, l.lineId(), "charge_catalogue", l.code(), l.payerShareMinor(), null, null)).toList();
        repo.replaceLines(tenantId, claimId, lines);
        List<ClaimSubmissionGateway.Line> gwLines = lines.stream().map(l -> new ClaimSubmissionGateway.Line(l.codeSystem(), l.code(), l.claimedMinor())).toList();
        return new Prepared(claimId, tenantId, gateway, new ClaimSubmissionGateway.Submission(claimId, preauthRef, payerIdentifier, claimed, inv.currency(), docs, gwLines),
                status, null);
    }

    // ---------------------------------------------------------------- settlement, rejection

    /**
     * Posts the insurer's remittance: paid goes to the invoice as an insurance payment, each deduction waits in the decision queue.
     * The same settlementRef again changes nothing (replayed); the same ref with other figures is 409 SETTLEMENT_REF_CONFLICT.
     */
    @Transactional
    public ClaimDetail settle(UUID staffId, String ip, UUID claimId, SettlementRequest req) {
        UUID tenantId = tenantContext.current();
        ClaimRow c = repo.find(tenantId, claimId, true).orElseThrow(() -> ApiException.notFound("Claim not found."));
        String ref = req.settlementRef().trim();
        List<DeductionRequest> deductions = req.deductions() == null ? List.of() : req.deductions();
        long deducted = deductions.stream().mapToLong(DeductionRequest::amountMinor).sum();
        long paid = req.paidMinor();
        var earlier = repo.settlementByRef(tenantId, claimId, ref);
        if (earlier.isPresent()) {
            Object[] e = earlier.get();
            if ("settlement".equals(e[0]) && (long) e[1] == paid && (long) e[2] == deducted) return detail(tenantId, c, true);
            throw conflict("settlement-ref-conflict", "SETTLEMENT_REF_CONFLICT", "Remittance already recorded",
                    "That remittance reference was already recorded with different amounts.");
        }
        if (!OPEN.contains(c.status())) {
            throw conflict("claim-not-open", "CLAIM_NOT_OPEN", "Claim cannot take a settlement", "This claim is " + c.status() + "; it cannot take a settlement.");
        }
        if (paid + deducted <= 0) {
            throw unprocessable("settlement-empty", "SETTLEMENT_EMPTY", "Nothing to post", "A remittance needs a payment or a deduction.");
        }
        if (c.paidMinor() + c.deductedMinor() + paid + deducted > c.claimedMinor()) {
            throw unprocessable("settlement-exceeds-claim", "SETTLEMENT_EXCEEDS_CLAIM", "More than was claimed",
                    "Paid and deducted together would be more than the claim of " + major(c, c.claimedMinor()) + ". Check the remittance.");
        }
        UUID settlementId = repo.insertSettlement(tenantId, claimId, ref, "settlement", paid, deducted, staffId)
                .orElseThrow(() -> conflict("settlement-ref-conflict", "SETTLEMENT_REF_CONFLICT", "Remittance already recorded", "That remittance reference was already recorded."));
        if (paid > 0) { // the atomic payment path: billing locks the invoice, refuses more than the payer owes, writes the 'insurance' payment and its audit
            ledger.recordPayerPayment(tenantId, staffId, ip, c.invoiceId(), new Money(paid, Currency.getInstance(c.currency())).amount(), ref);
        }
        for (DeductionRequest d : deductions) {
            repo.insertDeduction(tenantId, claimId, settlementId, d.amountMinor(), d.reasonCode().trim(), blankToNull(d.reason()));
        }
        long totalPaid = c.paidMinor() + paid, totalDeducted = c.deductedMinor() + deducted;
        boolean settled = totalPaid + totalDeducted == c.claimedMinor();
        String to = settled ? "settled" : "partially_paid";
        repo.addTotals(tenantId, claimId, paid, deducted, to, settled);
        repo.insertEvent(tenantId, claimId, "settlement", c.status(), to, null, "settlement:" + ref, staffId);
        record(tenantId, staffId, ip, "insurance.claim_settlement_posted", claimId, Map.of("status", c.status(), "paidMinor", c.paidMinor(), "deductedMinor", c.deductedMinor()),
                Map.of("status", to, "settlementRef", ref, "paidMinor", totalPaid, "deductedMinor", totalDeducted, "deductions", deductions.size()));
        if (settled) {
            events.publish(tenantId, DomainEventType.INSURANCE_CLAIM_SETTLED, claimId, Map.of("claimId", claimId, "paidMinor", totalPaid, "deductionMinor", totalDeducted));
        }
        return detail(tenantId, repo.find(tenantId, claimId, false).orElseThrow(), false);
    }

    /** The insurer rejected the claim (or what is left of it): the unpaid rest goes to the decision queue with the reason. Idempotent per noticeRef. */
    @Transactional
    public ClaimDetail reject(UUID staffId, String ip, UUID claimId, RejectionRequest req) {
        UUID tenantId = tenantContext.current();
        ClaimRow c = repo.find(tenantId, claimId, true).orElseThrow(() -> ApiException.notFound("Claim not found."));
        String ref = req.noticeRef().trim();
        long rest = c.claimedMinor() - c.paidMinor() - c.deductedMinor();
        var earlier = repo.settlementByRef(tenantId, claimId, ref);
        if (earlier.isPresent()) {
            if ("rejection".equals(earlier.get()[0])) return detail(tenantId, c, true);
            throw conflict("settlement-ref-conflict", "SETTLEMENT_REF_CONFLICT", "Reference already used", "That reference was already used for a remittance.");
        }
        if (!OPEN.contains(c.status()) || rest <= 0) {
            throw conflict("claim-not-open", "CLAIM_NOT_OPEN", "Claim cannot be rejected", "This claim is " + c.status() + "; it has nothing left to reject.");
        }
        UUID settlementId = repo.insertSettlement(tenantId, claimId, ref, "rejection", 0, rest, staffId)
                .orElseThrow(() -> conflict("settlement-ref-conflict", "SETTLEMENT_REF_CONFLICT", "Reference already used", "That reference was already recorded."));
        repo.insertDeduction(tenantId, claimId, settlementId, rest, req.reasonCode().trim(), blankToNull(req.reason()));
        repo.addTotals(tenantId, claimId, 0, rest, "rejected", false);
        repo.insertEvent(tenantId, claimId, "rejection", c.status(), "rejected", blankToNull(req.reason()), "rejection:" + ref, staffId);
        record(tenantId, staffId, ip, "insurance.claim_rejected", claimId, Map.of("status", c.status()), Map.of("status", "rejected", "noticeRef", ref, "deductedMinor", rest));
        return detail(tenantId, repo.find(tenantId, claimId, false).orElseThrow(), false);
    }

    // ---------------------------------------------------------------- status sync and query reply

    record Pending(UUID tenantId, ClaimRow claim, ClaimSubmissionGateway gateway) {
    }

    @Transactional(propagation = Propagation.MANDATORY)
    Pending pending(UUID claimId, Set<String> statuses, String code) {
        UUID tenantId = tenantContext.current();
        ClaimRow c = repo.find(tenantId, claimId, false).orElseThrow(() -> ApiException.notFound("Claim not found."));
        if (c.externalRef() == null || !statuses.contains(c.status())) {
            throw conflict("claim-not-open", code, "Not possible now", "This claim is " + c.status() + "; this is not possible now.");
        }
        ClaimSubmissionGateway g = gateways.stream().filter(x -> x.jurisdiction().equalsIgnoreCase(c.market())).findFirst()
                .orElseThrow(() -> unprocessable("claim-adapter-unavailable", "CLAIM_ADAPTER_UNAVAILABLE", "Claims not connected", "Claims are not connected for this insurer's market yet."));
        return new Pending(tenantId, c, g);
    }

    /** Asks the partner where the claim stands and records a forward move (catching up after a lost notification). Redelivered events change nothing. */
    public ClaimDetail sync(UUID staffId, String ip, UUID claimId) {
        Pending p = tx.execute(s -> pending(claimId, OPEN, "CLAIM_NOT_OPEN"));
        ClaimSubmissionGateway.StatusUpdate u;
        try {
            u = p.gateway().status(p.claim().externalRef()).orElse(null);
        } catch (RuntimeException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "claim-partner-unavailable", "Claims partner unavailable",
                    "The status could not be fetched right now. Try again in a few minutes.", Map.of("code", "CLAIM_PARTNER_UNAVAILABLE"));
        }
        ClaimSubmissionGateway.StatusUpdate update = u;
        return tx.execute(s -> {
            ClaimRow c = repo.find(p.tenantId(), claimId, true).orElseThrow(ApiException::notFound);
            if (update == null || !PARTNER_STATUSES.contains(update.status()) || !Set.of("submitted", "under_review", "queried", "resubmitted").contains(c.status())
                    || update.status().equals(c.status())) {
                return detail(p.tenantId(), c, false);
            }
            String ref = update.eventId() == null ? null : "status:" + update.eventId();
            if (!repo.insertEvent(p.tenantId(), claimId, "queried".equals(update.status()) ? "query" : "status", c.status(), update.status(), blankToNull(update.queryText()), ref, staffId)) {
                return detail(p.tenantId(), c, true);
            }
            repo.setStatus(p.tenantId(), claimId, update.status());
            if (update.approvedMinor() != null && "approved".equals(update.status())) repo.setApproved(p.tenantId(), claimId, Math.min(update.approvedMinor(), c.claimedMinor()));
            record(p.tenantId(), staffId, ip, "insurance.claim_status_changed", claimId, Map.of("status", c.status()), Map.of("status", update.status()));
            return detail(p.tenantId(), repo.find(p.tenantId(), claimId, false).orElseThrow(), false);
        });
    }

    /** The desk's answer to an insurer query, sent through the partner and kept on the claim's timeline (thread = the claim's pre-auth, when it has one). */
    public ClaimDetail reply(UUID staffId, String ip, UUID claimId, String message) {
        Pending p = tx.execute(s -> pending(claimId, Set.of("queried"), "CLAIM_NOT_QUERIED"));
        try {
            p.gateway().respond(p.claim().externalRef(), message.trim());
        } catch (RuntimeException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "claim-partner-unavailable", "Claims partner unavailable",
                    "The reply could not be sent right now. Try again in a few minutes.", Map.of("code", "CLAIM_PARTNER_UNAVAILABLE"));
        }
        return tx.execute(s -> {
            ClaimRow c = repo.find(p.tenantId(), claimId, true).orElseThrow(ApiException::notFound);
            if ("queried".equals(c.status())) repo.setStatus(p.tenantId(), claimId, "under_review");
            repo.insertEvent(p.tenantId(), claimId, "reply", c.status(), "under_review", message.trim(), null, staffId);
            record(p.tenantId(), staffId, ip, "insurance.claim_query_answered", claimId, Map.of("status", c.status()), Map.of("status", "under_review")); // never the text
            return detail(p.tenantId(), repo.find(p.tenantId(), claimId, false).orElseThrow(), false);
        });
    }

    // ---------------------------------------------------------------- reads

    @Transactional
    public ClaimList list(String status, UUID payerId, String cursor, Integer limit) {
        UUID tenantId = tenantContext.current();
        int n = limit == null ? 50 : Math.max(1, Math.min(limit, 100));
        Instant before = null;
        UUID beforeId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] parts = cursor.split("_", 2);
                before = Instant.ofEpochSecond(0, Long.parseLong(parts[0]) * 1000);
                beforeId = UUID.fromString(parts[1]);
            } catch (RuntimeException e) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-cursor", "Invalid page", "The page marker is not valid.");
            }
        }
        List<ClaimRow> rows = repo.list(tenantId, blankToNull(status), payerId, before, beforeId, n);
        boolean more = rows.size() > n;
        List<ClaimRow> page = more ? rows.subList(0, n) : rows;
        ClaimRow last = page.isEmpty() ? null : page.get(page.size() - 1);
        String next = !more ? null : (last.createdAt().getEpochSecond() * 1_000_000L + last.createdAt().getNano() / 1000) + "_" + last.id();
        return new ClaimList(page.stream().map(ClaimService::summary).toList(), next);
    }

    @Transactional
    public ClaimDetail get(UUID claimId) {
        UUID tenantId = tenantContext.current();
        return detail(tenantId, repo.find(tenantId, claimId, false).orElseThrow(() -> ApiException.notFound("Claim not found.")), false);
    }

    /** Outstanding on sent claims by payer and ageing bucket (days since submission on the clinic's asOf date); asOf defaults to today. */
    @Transactional
    public Receivables receivables(LocalDate asOf) {
        UUID tenantId = tenantContext.current();
        LocalDate day = asOf == null ? clock.today(tenantId) : asOf;
        Map<String, long[]> byPayer = new LinkedHashMap<>();
        Map<String, ClaimRepository.OpenRow> first = new LinkedHashMap<>();
        for (ClaimRepository.OpenRow r : repo.open(tenantId, clock.dayStart(tenantId, day.plusDays(1)))) {
            long age = java.time.temporal.ChronoUnit.DAYS.between(clock.clinicDate(tenantId, r.submittedAt()), day);
            String key = r.payerId() + "|" + r.currency();
            first.putIfAbsent(key, r);
            long[] b = byPayer.computeIfAbsent(key, k -> new long[5]);
            b[age <= 30 ? 0 : age <= 60 ? 1 : age <= 90 ? 2 : 3] += r.outstandingMinor();
            b[4]++; // claim count
        }
        List<PayerReceivable> items = new ArrayList<>();
        byPayer.forEach((k, b) -> {
            ClaimRepository.OpenRow r = first.get(k);
            items.add(new PayerReceivable(r.payerId(), r.payerName(), r.currency(), (int) b[4], new Buckets(b[0], b[1], b[2], b[3], b[0] + b[1] + b[2] + b[3])));
        });
        return new Receivables(day, items);
    }

    // ---------------------------------------------------------------- helpers

    @Transactional(propagation = Propagation.MANDATORY)
    ClaimDetail detail(UUID tenantId, ClaimRow c, boolean replayed) {
        return new ClaimDetail(c.patientId(), summary(c),
                repo.lines(tenantId, c.id()).stream().map(l -> new ClaimLine(l.id(), l.invoiceLineId(), l.codeSystem(), l.code(), l.claimedMinor(), l.approvedMinor(), l.denialCode())).toList(),
                repo.deductions(tenantId, c.id()).stream().map(d -> new ClaimDeduction(d.id(), d.amountMinor(), d.reasonCode(), d.reason(), d.decision(), d.createdAt())).toList(),
                repo.events(tenantId, c.id()).stream().map(e -> new ClaimEvent(e.id(), e.kind(), e.fromStatus(), e.toStatus(), e.message(), e.createdAt())).toList(), replayed);
    }

    private static ClaimSummary summary(ClaimRow c) {
        return new ClaimSummary(c.id(), c.invoiceId(), c.patientId(), c.preauthId(), c.payerId(), c.payerName(), c.status(), c.externalRef(), c.currency(), c.claimedMinor(),
                c.approvedMinor(), c.paidMinor(), c.deductedMinor(), c.claimedMinor() - c.paidMinor(), c.submittedAt(), c.settledAt(), c.failureReason());
    }

    private static String major(ClaimRow c, long minor) {
        return new Money(minor, Currency.getInstance(c.currency())).amount().toPlainString();
    }

    private static String trim(String s, int max) {
        return s == null ? null : s.length() <= max ? s : s.substring(0, max);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static ApiException unprocessable(String slug, String code, String title, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, slug, title, detail, Map.of("code", code));
    }

    private static ApiException conflict(String slug, String code, String title, String detail) {
        return new ApiException(HttpStatus.CONFLICT, slug, title, detail, Map.of("code", code));
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, UUID claimId, Object before, Object after) {
        String[] actor = actors.findActor(tenantId, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, actor[0], actor[1], ip, action, "claim", claimId, before, after);
    }
}

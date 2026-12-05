package com.nabd.hms.billing;

import com.nabd.hms.billing.document.InvoiceDocumentService;
import com.nabd.hms.billing.dto.CheckoutContextResponse;
import com.nabd.hms.billing.dto.CheckoutRequest;
import com.nabd.hms.billing.dto.InvoiceResponse;
import com.nabd.hms.billing.dto.LineItemRequest;
import com.nabd.hms.billing.dto.PaymentRequest;
import com.nabd.hms.billing.dto.VisitCompletion;
import com.nabd.hms.clinical.api.RxShare;
import com.nabd.hms.clinical.api.SignedRxLines;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.VisitReadGate;
import com.nabd.hms.engagement.api.VisitRecalls;
import com.nabd.hms.patient.api.SecureDocumentLinks;
import com.nabd.hms.shared.FileStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-010: orchestrates the existing flows for a solo doctor, no new rules. Order: gate and read (nothing written) -> bill through
 * CheckoutService.checkout (the same call as the desk; at the terminal stop it settles and completes the visit, PLT-035) -> recall
 * order -> cash payment or UPI link -> secure links. Each step after the bill has its own transaction: a failed step is reported as a
 * warning code and the bill stands, because the existing desk screens can finish whatever did not run. The caller's Idempotency-Key
 * replays the whole answer; without it a second call finds the visit completed (409 ALREADY_COMPLETED).
 */
@Service
class VisitCompletionService {

    private static final Logger log = LoggerFactory.getLogger(VisitCompletionService.class);

    private record Prepared(List<LineItemRequest> lines) {
    }

    private final CheckoutService checkout;
    private final CheckoutRepository repo;
    private final CheckoutPrefill prefill;
    private final PaymentIntentService intents;
    private final SignedRxLines rx;
    private final RxShare rxShare;
    private final VisitRecalls recalls;
    private final VisitReadGate gate;
    private final InvoiceDocumentService documents;
    private final FileStore files;
    private final SecureDocumentLinks links;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final TransactionTemplate tx;

    VisitCompletionService(CheckoutService checkout, CheckoutRepository repo, CheckoutPrefill prefill, PaymentIntentService intents, SignedRxLines rx,
                           RxShare rxShare, VisitRecalls recalls, VisitReadGate gate, InvoiceDocumentService documents, FileStore files,
                           SecureDocumentLinks links, AuditService audit, ActorDirectory actors, TransactionTemplate tx) {
        this.checkout = checkout;
        this.repo = repo;
        this.prefill = prefill;
        this.intents = intents;
        this.rx = rx;
        this.rxShare = rxShare;
        this.recalls = recalls;
        this.gate = gate;
        this.documents = documents;
        this.files = files;
        this.links = links;
        this.audit = audit;
        this.actors = actors;
        this.tx = tx;
    }

    VisitCompletion.Response complete(Jwt jwt, UUID tenantId, UUID staffId, String ip, UUID visitId, VisitCompletion.Request req) {
        if (!has(jwt, "billing:edit")) {
            throw new ApiException(HttpStatus.FORBIDDEN, "payment-not-permitted", "Payment not permitted", "Your role cannot record payments.");
        }
        if ((req.share().rx() || req.share().receipt()) && !has(jwt, "patients:edit")) {
            throw new ApiException(HttpStatus.FORBIDDEN, "share-not-permitted", "Sharing not permitted", "Your role cannot send documents to patients.");
        }
        Prepared p = tx.execute(s -> prepare(jwt, tenantId, visitId));
        final InvoiceResponse bill = tx.execute(s -> checkout.checkout(tenantId, visitId, staffId, false, ip, new CheckoutRequest(p.lines(), null)));
        String status = tx.execute(s -> repo.findQueueEntryContext(tenantId, visitId).map(c -> c.queueStatus()).orElse("completed"));
        tx.executeWithoutResult(s -> audit.record(tenantId, "staff", staffId, actorName(tenantId, staffId), actorRole(tenantId, staffId), ip,
                "visit.completed_from_phone", "queue_entry", visitId, null,
                Map.of("invoiceId", bill.id(), "payment", req.payment().method(), "followUpDays", req.followUp() == null ? 0 : req.followUp().inDays(),
                        "shareRx", req.share().rx(), "shareReceipt", req.share().receipt())));

        List<String> warnings = new ArrayList<>();
        boolean followUpSet = false;
        if (req.followUp() != null) {
            try {
                tx.executeWithoutResult(s -> recalls.setFollowUp(tenantId, staffId, jwt, visitId, req.followUp().inDays(), req.followUp().reason()));
                followUpSet = true;
            } catch (RuntimeException e) {
                warnings.add("follow_up_failed");
                log.warn("visit {} follow-up not set: {}", visitId, why(e)); // log-phi-ok: exception class name
            }
        }

        InvoiceResponse inv = bill;
        UUID linkId = null;
        String linkUrl = null, qr = null;
        java.time.Instant linkExpires = null;
        boolean paid = "paid".equals(bill.status());
        BigDecimal balance = bill.balanceDue() == null ? BigDecimal.ZERO : bill.balanceDue();
        if (!paid && balance.signum() > 0) {
            if ("cash".equals(req.payment().method())) {
                try {
                    InvoiceResponse after = tx.execute(s -> checkout.recordPayment(tenantId, bill.id(), staffId, new PaymentRequest("cash", balance, null),
                            "visit-complete-" + visitId));
                    paid = "paid".equals(after.status());
                    inv = after;
                } catch (RuntimeException e) {
                    warnings.add("payment_failed");
                    log.warn("visit {} cash payment not recorded: {}", visitId, why(e)); // log-phi-ok: exception class name
                }
            } else {
                try {
                    PaymentIntentService.Created c = tx.execute(s -> intents.create(bill.id(), "link", null, "patient", null, staffId));
                    linkId = c.intentId();
                    linkUrl = c.url();
                    qr = c.qrPayload();
                    linkExpires = c.expiresAt();
                } catch (RuntimeException e) {
                    warnings.add("payment_link_failed");
                    log.warn("visit {} payment link not created: {}", visitId, why(e)); // log-phi-ok: exception class name
                }
            }
        }

        boolean rxShared = false;
        if (req.share().rx()) {
            if (tx.execute(s -> rx.signed(visitId)).isEmpty()) {
                warnings.add("rx_not_signed"); // a visit without a prescription has nothing to send
            } else {
                try {
                    tx.executeWithoutResult(s -> rxShare.sendSignedRx(tenantId, staffId, visitId, null, ip));
                    rxShared = true;
                } catch (RuntimeException e) {
                    warnings.add("rx_share_failed");
                    log.warn("visit {} Rx link not sent: {}", visitId, why(e)); // log-phi-ok: exception class name
                }
            }
        }
        boolean receiptShared = false;
        if (req.share().receipt()) {
            if (inv.payments().isEmpty()) {
                warnings.add("receipt_after_payment"); // a receipt needs a payment: a UPI link is paid later
            } else {
                final InvoiceResponse billed = inv;
                try {
                    tx.executeWithoutResult(s -> shareReceipt(staffId, ip, billed));
                    receiptShared = true;
                } catch (RuntimeException e) {
                    warnings.add("receipt_share_failed");
                    log.warn("visit {} receipt link not sent: {}", visitId, why(e)); // log-phi-ok: exception class name
                }
            }
        }
        return new VisitCompletion.Response(inv.id(), linkId, linkUrl, qr, linkExpires, "completed".equals(status) ? "completed" : "checkout_pending",
                paid, rxShared, receiptShared, followUpSet, warnings);
    }

    /** Read-only: the gates, then the bill the server would pre-fill (consult fee, the visit's finished procedures and lab orders, in-house Rx lines). */
    // @Transactional only so the tenancy rule sees the reads as in-transaction; the caller runs this inside tx.execute.
    @Transactional(readOnly = true)
    private Prepared prepare(Jwt jwt, UUID tenantId, UUID visitId) {
        gate.requireVisit(jwt, visitId); // IDC-001: out of scope looks like a missing visit
        CheckoutModels.QueueEntryContext ctx = repo.findQueueEntryContext(tenantId, visitId).orElseThrow(ApiException::notFound);
        if ("completed".equals(ctx.queueStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "already-completed", "Visit already completed", "This visit is already completed.",
                    Map.of("code", "ALREADY_COMPLETED"));
        }
        if (rx.hasUnsignedDraft(visitId)) {
            throw new ApiException(HttpStatus.CONFLICT, "rx-unsigned", "Prescription not signed", "Sign the prescription before closing the visit.",
                    Map.of("code", "RX_UNSIGNED"));
        }
        if (repo.findInvoiceByQueueEntry(tenantId, visitId).isPresent()) {
            return new Prepared(List.of()); // billed at an earlier stop: finishing must not charge again
        }
        List<LineItemRequest> lines = new ArrayList<>();
        CheckoutContextResponse c = checkout.getCheckoutContext(tenantId, visitId);
        if (!c.suggestedLines().isEmpty()) {
            var s = c.suggestedLines().get(0);
            lines.add(new LineItemRequest(s.chargeCode(), null, null, 1, null, null, null, null, s.tier(), null, null, null, null));
        }
        c.pendingProcedures().forEach(pc -> lines.add(new LineItemRequest(pc.code(), null, null, 1, null, null, null, null)));
        // a line the shelf cannot cover is left for the pharmacy: dispensing short needs a reason this flow does not ask for
        prefill.prefill(visitId).lines().stream().filter(l -> l.onHand() >= l.qty()).forEach(l ->
                lines.add(new LineItemRequest(l.chargeCode(), null, null, l.qty(), null, null, null, l.prescriptionItemId())));
        return new Prepared(lines);
    }

    private static String why(RuntimeException e) {
        return e instanceof ApiException a ? a.typeSlug() : e.getClass().getSimpleName();
    }

    private void shareReceipt(UUID staffId, String ip, InvoiceResponse inv) {
        byte[] pdf = documents.document(inv.id(), "a4", "receipt", staffId);
        // shortcut: billing documents are stored under the 'claim_pack' file purpose (see InvoiceRecordItems); give receipts their own with the next file purpose migration
        UUID fileId = files.storeGenerated(staffId, "claim_pack", "application/pdf", pdf, inv.patientId(), inv.queueEntryId());
        links.issueForFile(staffId, ip, fileId, inv.patientId(), null);
    }

    private String actorName(UUID tenantId, UUID staffId) {
        return actors.findActor(tenantId, staffId).map(ActorDirectory.Actor::name).orElse("Unknown");
    }

    private String actorRole(UUID tenantId, UUID staffId) {
        return actors.findActor(tenantId, staffId).map(ActorDirectory.Actor::role).orElse("Unknown");
    }

    private static boolean has(Jwt jwt, String permission) {
        List<String> permissions = jwt.getClaimAsStringList("permissions");
        return permissions != null && permissions.contains(permission);
    }
}

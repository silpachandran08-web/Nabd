package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.GatewayRefundDtos;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.money.Money;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * FIN-021: send an approved refund back to the original gateway payment (UPI/card), or record it in cash. The gateway is called
 * between two short tenant transactions, never inside one. The negative payment is written only when the signed refund.processed
 * webhook arrives (through {@link PaymentIntentService#receive}); refund.failed keeps the reason for the desk, which can retry or
 * pay cash. Booking deposits (patient_advances) go back the same way after a timely cancel.
 */
@Service
public class GatewayRefundService {

    private static final Logger log = LoggerFactory.getLogger(GatewayRefundService.class);
    private static final String REFUSED = "The payment gateway refused the refund.";

    private final List<PaymentGatewayPort> gateways;
    private final GatewayRefundRepository repo;
    private final RefundRepository refunds;
    private final TenantContext tenantContext;
    private final TenantScope scope;
    private final ClinicClock clock;
    private final AuditService audit;
    private final EventPublisher events;
    private final NotificationPort notifications;
    private final DayCloseService dayClose;
    private final ActorDirectory actors;

    GatewayRefundService(List<PaymentGatewayPort> gateways, GatewayRefundRepository repo, RefundRepository refunds, TenantContext tenantContext,
                         TenantScope scope, ClinicClock clock, AuditService audit, EventPublisher events, NotificationPort notifications,
                         DayCloseService dayClose, ActorDirectory actors) {
        this.gateways = gateways;
        this.repo = repo;
        this.refunds = refunds;
        this.tenantContext = tenantContext;
        this.scope = scope;
        this.clock = clock;
        this.audit = audit;
        this.events = events;
        this.notifications = notifications;
        this.dayClose = dayClose;
        this.actors = actors;
    }

    private record Pending(UUID id, PaymentGatewayPort gw, String gatewayRef, long amountMinor, String currency) {
    }

    // ---- refund to source (desk) --------------------------------------------------------------------------------------------

    /** Not @Transactional on purpose (the gateway call must sit outside any tx), so the tenant comes from the caller's token. */
    public GatewayRefundDtos.Started refundToSource(UUID tenantId, UUID requestId, UUID paymentId, BigDecimal amount, UUID staffId, String ip) {
        Pending p = scope.run(tenantId, () -> {
            var req = approvedRequest(tenantId, requestId);
            GatewayRefundRepository.Source src = repo.source(tenantId, paymentId).filter(s -> s.invoiceId().equals(req.invoiceId()))
                    .orElseThrow(GatewayRefundService::unknownPayment);
            if (src.gateway() == null || src.gatewayRef() == null) {
                throw new ApiException(HttpStatus.CONFLICT, "not-gateway-payment", "Not a gateway payment",
                        "This payment was recorded by hand. Refund it in cash.", Map.of("code", "NOT_GATEWAY_PAYMENT"));
            }
            long minor = checkRoom(tenantId, req, paymentId, amount);
            PaymentGatewayPort gw = gateways.stream().filter(g -> g.provider().equals(src.gateway()) && g.connected(tenantId)).findFirst()
                    .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "gateway-not-connected", "No payment gateway connected",
                            "The gateway that took this payment is not connected. Refund it in cash.", Map.of("code", "GATEWAY_NOT_CONNECTED")));
            UUID id = repo.insertPaymentRefund(tenantId, paymentId, requestId, src.gateway(), minor, src.currency(), staffId);
            staffAudit(tenantId, staffId, ip, "billing.gateway_refund_requested", requestId, null,
                    Map.of("gatewayRefundId", id, "paymentId", paymentId, "amountMinor", minor, "provider", src.gateway()));
            return new Pending(id, gw, src.gatewayRef(), minor, src.currency());
        });
        return send(tenantId, p);
    }

    /**
     * Calls the gateway outside any transaction (p.id() is the idempotency key / receipt), then stores its answer. Only a definite
     * refusal fails the row; the desk sees why. Any other error may have come after the gateway accepted (FIN-021-D5), so the row stays
     * processing: it still counts against the refundable room, which blocks a second refund of the same money.
     * shortcut: an unconfirmed refund stays processing until the webhook names it by receipt; add a fetchRefund status check when a real adapter lands.
     */
    private GatewayRefundDtos.Started send(UUID tenantId, Pending p) {
        PaymentGatewayPort.Refund r;
        try {
            r = p.gw().refund(tenantId, p.gatewayRef(), p.amountMinor(), p.currency(), p.id());
        } catch (PaymentGatewayPort.RefundRefused | UnsupportedOperationException e) {
            return refused(tenantId, p, e);
        } catch (RuntimeException e) {
            log.warn("gateway refund {} unconfirmed: {}", p.id(), e.getClass().getSimpleName()); // log-phi-ok: id and exception class
            return new GatewayRefundDtos.Started(p.id(), "processing", null);
        }
        scope.run(tenantId, () -> repo.accepted(p.id(), r.providerRefundId()));
        return new GatewayRefundDtos.Started(p.id(), "processing", null);
    }

    private GatewayRefundDtos.Started refused(UUID tenantId, Pending p, RuntimeException e) {
        log.warn("gateway refund {} refused: {}", p.id(), e.getClass().getSimpleName()); // log-phi-ok: id and exception class
        String reason = reason(e.getMessage());
        scope.run(tenantId, () -> {
            if (repo.complete(p.id(), "failed", reason, clock.now()) == 0) return; // a webhook settled it first
            audit.record(tenantId, "system", null, "Payment gateway", "System", null, "billing.gateway_refund_failed", "gateway_refund", p.id(),
                    Map.of("status", "processing"), Map.of("status", "failed", "reason", reason));
        });
        return new GatewayRefundDtos.Started(p.id(), "failed", reason);
    }

    // ---- cash (desk fallback) -----------------------------------------------------------------------------------------------

    @Transactional
    public GatewayRefundDtos.Sources cashRefund(UUID requestId, UUID paymentId, BigDecimal amount, UUID staffId, String ip) {
        UUID tenantId = tenantContext.current();
        dayClose.requireTodayOpen(tenantId);
        var req = approvedRequest(tenantId, requestId);
        GatewayRefundRepository.Source src = repo.source(tenantId, paymentId).filter(s -> s.invoiceId().equals(req.invoiceId()))
                .orElseThrow(GatewayRefundService::unknownPayment);
        long minor = checkRoom(tenantId, req, paymentId, amount);
        refunds.insertRefundPayment(tenantId, req.invoiceId(), "cash", BigDecimal.valueOf(-minor, RefundService.exponent(src.currency())),
                staffId, requestId, paymentId);
        String status = settle(tenantId, req.invoiceId());
        staffAudit(tenantId, staffId, ip, "billing.refund_paid_cash", requestId, null,
                Map.of("paymentId", paymentId, "amountMinor", minor, "invoiceStatus", status));
        return sources(tenantId, req);
    }

    @Transactional(readOnly = true)
    public GatewayRefundDtos.Sources sources(UUID requestId) {
        UUID tenantId = tenantContext.current();
        var req = refunds.findRequest(tenantId, requestId).orElseThrow(() -> ApiException.notFound("Refund request not found."));
        return sources(tenantId, req);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // runs inside the caller's tx / TenantScope.run
    private GatewayRefundDtos.Sources sources(UUID tenantId, RefundRepository.RequestRow req) {
        int exp = RefundService.exponent(req.currency());
        List<GatewayRefundRepository.Refund> all = repo.forRequest(tenantId, req.id());
        List<GatewayRefundDtos.Source> out = new ArrayList<>();
        for (Map.Entry<UUID, Long> t : targets(req).entrySet()) {
            var src = repo.source(tenantId, t.getKey()).orElse(null);
            long processing = 0;
            List<GatewayRefundDtos.Attempt> attempts = new ArrayList<>();
            for (var r : all) {
                if (!t.getKey().equals(r.paymentId())) continue;
                if ("processing".equals(r.status())) processing += r.amountMinor();
                attempts.add(new GatewayRefundDtos.Attempt(r.id(), BigDecimal.valueOf(r.amountMinor(), exp), r.status(), r.failureReason(),
                        r.createdAt(), r.completedAt()));
            }
            long refunded = repo.committedMinor(tenantId, req.id(), t.getKey()) - processing;
            out.add(new GatewayRefundDtos.Source(t.getKey(), src == null ? null : src.method(), src != null && src.gateway() != null && src.gatewayRef() != null,
                    BigDecimal.valueOf(t.getValue(), exp), BigDecimal.valueOf(refunded, exp), BigDecimal.valueOf(processing, exp),
                    BigDecimal.valueOf(Math.max(0, t.getValue() - refunded - processing), exp), attempts));
        }
        return new GatewayRefundDtos.Sources(req.id(), req.currency(), req.status(), out);
    }

    // ---- webhook outcome ----------------------------------------------------------------------------------------------------

    /** refund.processed / refund.failed from the signed webhook. Idempotent: a refund that already left processing is left alone. */
    @Transactional(propagation = Propagation.MANDATORY)
    void onRefundEvent(String provider, PaymentGatewayPort.Event ev) {
        UUID tenantId = tenantContext.current();
        // An unknown refund id may be a webhook that beat our own write of provider_refund_id: fail so the event is retried.
        GatewayRefundRepository.Refund r = (ev.gatewayRef() == null ? Optional.<GatewayRefundRepository.Refund>empty()
                : repo.lockByProviderId(provider, ev.gatewayRef())).or(() -> unconfirmed(provider, ev))
                .orElseThrow(() -> new IllegalStateException("unknown refund"));
        if (!"processing".equals(r.status())) return;
        if ("refund.failed".equals(ev.type())) {
            String reason = reason(ev.reason());
            if (repo.complete(r.id(), "failed", reason, clock.now()) == 0) return;
            audit.record(tenantId, "system", null, "Payment gateway", "System", null, "billing.gateway_refund_failed", "gateway_refund", r.id(),
                    Map.of("status", "processing"), Map.of("status", "failed", "reason", reason));
            return;
        }
        if (!"refund.processed".equals(ev.type())) return;
        if (repo.complete(r.id(), "processed", null, clock.now()) == 0) return;
        Map<String, Object> data = new HashMap<>();
        data.put("gatewayRefundId", r.id());
        data.put("amountMinor", r.amountMinor());
        if (r.paymentId() != null) {
            var src = repo.source(tenantId, r.paymentId()).orElseThrow();
            refunds.lockInvoice(tenantId, src.invoiceId());
            refunds.insertRefundPayment(tenantId, src.invoiceId(), src.method(), BigDecimal.valueOf(-r.amountMinor(), RefundService.exponent(r.currency())),
                    r.requestedBy(), r.refundRequestId(), r.paymentId());
            String status = settle(tenantId, src.invoiceId());
            data.put("source", "payment");
            data.put("refundRequestId", r.refundRequestId());
            audit.record(tenantId, "system", null, "Payment gateway", "System", null, "billing.gateway_refund_processed", "refund_request",
                    r.refundRequestId(), Map.of("status", "processing"),
                    Map.of("status", "processed", "gatewayRefundId", r.id(), "amountMinor", r.amountMinor(), "invoiceStatus", status));
        } else {
            var adv = repo.lockAdvance(r.advanceId()).orElseThrow();
            if (repo.moveAdvance(adv.id(), "held", "refunded", null, clock.now()) == 0) {
                // FIN-021-D1: the advance left 'held' some other way; record the gateway outcome only, no refund event or message
                log.warn("deposit refund {} processed for advance {} in status {}", r.id(), adv.id(), adv.status()); // log-phi-ok: ids and status
                audit.record(tenantId, "system", null, "Payment gateway", "System", null, "billing.gateway_refund_processed", "gateway_refund", r.id(),
                        Map.of("status", "processing"), Map.of("status", "processed", "advanceId", adv.id(), "advanceStatus", adv.status()));
                return;
            }
            data.put("source", "deposit");
            audit.record(tenantId, "system", null, "Payment gateway", "System", null, "billing.deposit_refunded", "patient_advance", adv.id(),
                    Map.of("status", adv.status()), Map.of("status", "refunded", "gatewayRefundId", r.id(), "amountMinor", r.amountMinor()));
            String first = repo.patientFirstName(tenantId, adv.patientId()).orElse("");
            // no approved template must not undo the refund record: request() would throw and roll the webhook back
            if (notifications.sendable(NotificationPurpose.DEPOSIT_REFUNDED, null)) notifications.request(new NotificationRequest(NotificationPurpose.DEPOSIT_REFUNDED, "patient_advance", adv.id(), adv.patientId(),
                    null, null, List.of(first), null, null, null, "deprefund-" + adv.id())); // blocked (no consent) is fine: the money still went back
        }
        events.publish(tenantId, DomainEventType.GATEWAY_REFUND_PROCESSED, r.id(), data);
    }

    /** FIN-021-D5: the send failed after the gateway accepted, so we never stored its refund id; the webhook's receipt is our id. */
    @Transactional(propagation = Propagation.MANDATORY) // runs inside onRefundEvent's tx
    private Optional<GatewayRefundRepository.Refund> unconfirmed(String provider, PaymentGatewayPort.Event ev) {
        if (ev.refundRef() == null || ev.gatewayRef() == null) return Optional.empty();
        UUID id;
        try {
            id = UUID.fromString(ev.refundRef());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        Optional<GatewayRefundRepository.Refund> r = repo.lockUnconfirmed(id, provider);
        r.ifPresent(x -> repo.accepted(x.id(), ev.gatewayRef()));
        return r;
    }

    // ---- deposit refund (timely cancel) -------------------------------------------------------------------------------------

    /**
     * Sends a held deposit back to where it was paid. Idempotent: a repeated cancel event finds the live refund and does nothing.
     * shortcut: a refused deposit refund leaves the advance held with a failed gateway_refunds row; the desk refunds it by hand
     * (applies at the next checkout otherwise). Upgrade to a desk worklist when deposits see real volume.
     */
    public void refundAdvance(UUID tenantId, UUID advanceId) {
        Pending p = scope.run(tenantId, () -> {
            var adv = repo.lockAdvance(advanceId).orElse(null);
            if (adv == null || !"held".equals(adv.status()) || adv.heldMinor() <= 0 || adv.gatewayRef() == null) return null;
            PaymentGatewayPort gw = gateways.stream().filter(g -> g.provider().equals(adv.provider())).findFirst().orElse(null);
            if (gw == null) return null;
            Optional<UUID> id = repo.insertAdvanceRefund(tenantId, advanceId, adv.provider(), adv.heldMinor(), adv.currency());
            if (id.isEmpty()) return null;
            audit.record(tenantId, "system", null, "Deposit policy", "System", null, "billing.deposit_refund_requested", "patient_advance", advanceId,
                    null, Map.of("gatewayRefundId", id.get(), "amountMinor", adv.heldMinor()));
            return new Pending(id.get(), gw, adv.gatewayRef(), adv.heldMinor(), adv.currency());
        });
        if (p != null) send(tenantId, p);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------------

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // runs inside the caller's tx / TenantScope.run
    private RefundRepository.RequestRow approvedRequest(UUID tenantId, UUID requestId) {
        var req = refunds.findRequest(tenantId, requestId).orElseThrow(() -> ApiException.notFound("Refund request not found."));
        refunds.lockInvoice(tenantId, req.invoiceId()); // serialises refunds of one invoice
        if (!"approved".equals(req.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "request-not-approved", "Refund not approved",
                    "Only an approved refund can be paid out.", Map.of("code", "REQUEST_NOT_APPROVED"));
        }
        return req;
    }

    /** The amount must fit in what this request allocated to the payment, less what already went back or is in flight. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // runs inside the caller's tx / TenantScope.run
    private long checkRoom(UUID tenantId, RefundRepository.RequestRow req, UUID paymentId, BigDecimal amount) {
        Long allocated = targets(req).get(paymentId);
        if (allocated == null) throw unknownPayment();
        long minor;
        try {
            minor = Money.of(amount, req.currency()).amountMinor();
        } catch (ArithmeticException e) { // FIN-021-D3: too large for minor units is still just more than can go back
            throw RefundService.exceeds();
        }
        if (minor <= 0 || minor > allocated - repo.committedMinor(tenantId, req.id(), paymentId)) throw RefundService.exceeds();
        return minor;
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // runs inside the caller's tx / TenantScope.run
    private Map<UUID, Long> targets(RefundRepository.RequestRow req) {
        List<Map<String, Object>> raw = refunds.fromJson(req.refundToJson(), new TypeReference<List<Map<String, Object>>>() { });
        Map<UUID, Long> out = new java.util.LinkedHashMap<>();
        if (raw != null) raw.forEach(m -> out.put(UUID.fromString((String) m.get("paymentId")), ((Number) m.get("amountMinor")).longValue()));
        return out;
    }

    /** Same status rule as {@link RefundService#approve}. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // runs inside the caller's tx / TenantScope.run
    private String settle(UUID tenantId, UUID invoiceId) {
        var inv = refunds.lockInvoice(tenantId, invoiceId).orElseThrow();
        long credits = refunds.sumCredits(tenantId, invoiceId);
        long netPaid = refunds.netPaidMinor(tenantId, invoiceId);
        int exp = RefundService.exponent(inv.currency());
        String status = credits >= inv.totalMinor() ? "refunded"
                : InvoiceStatus.derive(inv.status(), BigDecimal.valueOf(inv.totalMinor() - credits, exp), BigDecimal.valueOf(netPaid, exp));
        refunds.syncInvoice(tenantId, invoiceId, status);
        return status;
    }

    private void staffAudit(UUID tenantId, UUID staffId, String ip, String action, UUID requestId, Object before, Object after) {
        String[] actor = actors.findActor(tenantId, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, actor[0], actor[1], ip, action, "refund_request", requestId, before, after);
    }

    /** Gateway failure text, trimmed to the column; never patient data (the gateway does not have any). */
    private static String reason(String text) {
        String t = text == null || text.isBlank() ? REFUSED : text.strip();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    private static ApiException unknownPayment() {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "unknown-payment", "Unknown payment", "That payment is not part of this refund.",
                Map.of("code", "UNKNOWN_PAYMENT"));
    }
}

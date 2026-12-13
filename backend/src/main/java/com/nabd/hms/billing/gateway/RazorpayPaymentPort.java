package com.nabd.hms.billing.gateway;

import com.nabd.hms.billing.PaymentGatewayPort;
import com.nabd.hms.common.TenantScope;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * FIN-020: the production {@link PaymentGatewayPort} for India. It bridges the payment-intent flow to the clinic's own connected Razorpay
 * account (FIN-019): hosted UPI link or dynamic single-use UPI QR for the exact server-priced amount, reconciliation reads and webhook
 * parsing. The clinic's keys are read in a short tenant transaction and every HTTP call is made outside any transaction. Nothing but the
 * intent id goes to the gateway as a reference: no patient name, phone or line items. Refunds to source stay unsupported here (FIN-021).
 * shortcut: payload shapes follow the public Razorpay docs and the local fake server in the test, not a live sandbox.
 */
@Component
public class RazorpayPaymentPort implements PaymentGatewayPort {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final GatewayAccountStore store;
    private final RazorpayGateway razorpay;
    private final TenantScope scope;

    RazorpayPaymentPort(GatewayAccountStore store, RazorpayGateway razorpay, TenantScope scope) {
        this.store = store;
        this.razorpay = razorpay;
        this.scope = scope;
    }

    @Override
    public String provider() {
        return "razorpay";
    }

    @Override
    public boolean connected(UUID tenantId) {
        return account().isPresent();
    }

    @Override
    public Optional<byte[]> webhookSecret(UUID tenantId) {
        return account().flatMap(store::webhookSecret).filter(s -> !s.isBlank()).map(s -> s.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public Order createOrder(UUID tenantId, UUID intentId, long amountMinor, String currency, String kind, Instant expiresAt) {
        PaymentGateway.Credentials keys = keys(tenantId);
        try {
            if ("qr".equals(kind)) {
                PaymentGateway.PaymentLink qr = razorpay.createQr(keys, amountMinor, currency, intentId.toString(), expiresAt);
                return new Order(qr.id(), null, qr.url());
            }
            PaymentGateway.PaymentLink l = razorpay.createLink(keys, amountMinor, currency, intentId.toString(), "Payment to your clinic", expiresAt);
            return new Order(l.id(), l.url(), null);
        } catch (GatewayException e) {
            throw new com.nabd.hms.common.ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "gateway-unavailable", "Gateway not reachable",
                    "The payment gateway could not be reached. Try again in a minute, or record the payment by hand.");
        }
    }

    @Override
    public OrderState fetchOrder(UUID tenantId, String providerOrderId) {
        PaymentGateway.PayState s = razorpay.fetchState(keys(tenantId), providerOrderId);
        return new OrderState(s.paid(), s.failed(), s.paymentRef());
    }

    @Override
    public Event parse(byte[] body) {
        JsonNode n = JSON.readTree(body);
        String event = n.path("event").asString("");
        JsonNode p = n.path("payload");
        JsonNode pay = p.path("payment").path("entity");
        JsonNode ref = p.path("refund").path("entity");
        String order = firstNonBlank(p.path("payment_link").path("entity").path("id").asString(null), p.path("qr_code").path("entity").path("id").asString(null));
        return switch (event) {
            // payment_link.paid and qr_code.credited both mean captured money for the order they name
            case "payment_link.paid" -> new Event("rzp:" + event + ":" + pay.path("id").asString(), "order.paid", order, pay.path("id").asString(null), amount(pay));
            case "qr_code.credited" -> new Event("rzp:" + event + ":" + pay.path("id").asString(), "payment.captured", order, pay.path("id").asString(null), amount(pay));
            case "payment.failed" -> new Event("rzp:" + event + ":" + pay.path("id").asString(), "payment.failed", order, pay.path("id").asString(null), amount(pay));
            case "refund.processed", "refund.failed" -> new Event("rzp:" + event + ":" + ref.path("id").asString(), event, null, ref.path("id").asString(null),
                    amount(ref), ref.path("status").asString(null), ref.path("receipt").asString(null));
            default -> new Event("rzp:" + event + ":" + n.path("created_at").asLong(0) + ":" + pay.path("id").asString(""), event, null, null, null);
        };
    }

    private Optional<GatewayAccountStore.Account> account() {
        return store.current().filter(a -> "verified".equals(a.status()) && "razorpay".equals(a.provider()));
    }

    /** Short tenant transaction for the key read; the caller makes the HTTP call afterwards, outside it. */
    private PaymentGateway.Credentials keys(UUID tenantId) {
        return scope.run(tenantId, () -> store.credentials(account().orElseThrow(() -> new com.nabd.hms.common.ApiException(
                org.springframework.http.HttpStatus.CONFLICT, "gateway-not-connected", "No payment gateway connected", "Connect a payment gateway in settings."))));
    }

    private static Long amount(JsonNode e) {
        return e.has("amount") ? e.path("amount").asLong() : null;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}

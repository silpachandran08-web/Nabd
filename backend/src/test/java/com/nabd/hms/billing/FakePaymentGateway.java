package com.nabd.hms.billing;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** FIN-020 test adapter ("fake"): connected only for tenants a test registers; secrets are generated at test time. */
@Component
public class FakePaymentGateway implements PaymentGatewayPort {

    private static final Map<UUID, byte[]> SECRETS = new ConcurrentHashMap<>();
    private static final Set<String> PAID_AT_GATEWAY = ConcurrentHashMap.newKeySet();
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Connects the tenant and returns its fresh signing secret. */
    public static byte[] connect(UUID tenantId) {
        byte[] s = new byte[32];
        new SecureRandom().nextBytes(s);
        SECRETS.put(tenantId, s);
        return s;
    }

    /** The gateway now reports this order as paid (for the poller) without any webhook having arrived. */
    public static void payAtGateway(String orderId) {
        PAID_AT_GATEWAY.add(orderId);
    }

    /** FIN-021: while set, refund() is refused outright with this message (the gateway said no before accepting the refund). */
    public static volatile String refuseRefunds;

    /** FIN-021-D5: while set, refund() accepts the refund and then throws (a timeout after the gateway said yes). */
    public static volatile boolean acceptThenFail;

    /** FIN-021-D5: refunds the gateway accepted, by our refund id (the idempotency key) to tenant; a repeated key is not a second refund. */
    public static final Map<UUID, UUID> ACCEPTED = new ConcurrentHashMap<>();

    /** FIN-021 QA: whether a DB transaction was open on the calling thread at the last refund() / createOrder() (null = not called yet). */
    public static volatile Boolean refundCalledInTx;
    public static volatile Boolean orderCalledInTx;

    /** FIN-021: the refund webhook body; gatewayRef ("ref") is the provider refund id. */
    public static String refundEvent(String eventId, String type, String providerRefundId, long amountMinor, String reason) {
        return "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"ref\":\"" + providerRefundId + "\",\"amount\":" + amountMinor
                + (reason == null ? "" : ",\"reason\":\"" + reason + "\"") + "}";
    }

    /** FIN-021-D5: the same, also echoing our refund id as the receipt (what a gateway sends back for a refund we never heard about). */
    public static String refundEvent(String eventId, String type, String providerRefundId, long amountMinor, String reason, UUID receipt) {
        String b = refundEvent(eventId, type, providerRefundId, amountMinor, reason);
        return b.substring(0, b.length() - 1) + ",\"receipt\":\"" + receipt + "\"}";
    }

    public static String sign(byte[] secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String event(String eventId, String type, String orderId, long amountMinor) {
        return "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"order\":\"" + orderId + "\",\"ref\":\"pay_" + eventId + "\",\"amount\":" + amountMinor + "}";
    }

    @Override public String provider() { return "fake"; }

    @Override public boolean connected(UUID tenantId) { return SECRETS.containsKey(tenantId); }

    @Override public Optional<byte[]> webhookSecret(UUID tenantId) { return Optional.ofNullable(SECRETS.get(tenantId)); }

    @Override
    public Order createOrder(UUID tenantId, UUID intentId, long amountMinor, String currency, String kind, Instant expiresAt) {
        orderCalledInTx = org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
        String id = "order_" + intentId.toString().replace("-", "");
        return "qr".equals(kind) ? new Order(id, null, "upi://pay?pa=clinic@bank&am=" + amountMinor + "&tr=" + id)
                : new Order(id, "https://pay.example.test/" + id, null);
    }

    @Override
    public OrderState fetchOrder(UUID tenantId, String providerOrderId) {
        return new OrderState(PAID_AT_GATEWAY.contains(providerOrderId), false, "pay_poll_" + providerOrderId);
    }

    @Override
    public Refund refund(UUID tenantId, String gatewayPaymentRef, long amountMinor, String currency, UUID refundId) {
        refundCalledInTx = org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
        String refused = refuseRefunds;
        if (refused != null) throw new PaymentGatewayPort.RefundRefused(refused);
        ACCEPTED.putIfAbsent(refundId, tenantId);
        if (acceptThenFail) throw new IllegalStateException("read timed out");
        return new Refund("rfnd_" + refundId.toString().replace("-", ""));
    }

    @Override
    public Event parse(byte[] body) {
        JsonNode n = JSON.readTree(body);
        return new Event(n.path("eventId").asString(), n.path("type").asString(), n.path("order").asString(null),
                n.path("ref").asString(null), n.has("amount") ? n.path("amount").asLong() : null, n.path("reason").asString(null),
                n.path("receipt").asString(null));
    }
}

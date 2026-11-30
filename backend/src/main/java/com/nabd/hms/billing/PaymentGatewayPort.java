package com.nabd.hms.billing;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * FIN-020: what the payment-intent flow needs from a gateway adapter (Razorpay, Tap, HyperPay). FIN-019 (gateway connect)
 * supplies the production adapters and the per-tenant credentials; with no connected adapter the desk falls back to
 * recording payments (409 GATEWAY_NOT_CONNECTED). Adapters are called inside the tenant transaction (refunds: outside it); they hold no card data.
 */
public interface PaymentGatewayPort {

    /** Path segment of the webhook URL and value of payment_intents.provider, e.g. "razorpay". */
    String provider();

    /** True when the bound tenant has a verified account at this gateway. */
    boolean connected(UUID tenantId);

    /** The tenant's webhook signing secret (HMAC-SHA256 of the raw body, hex), empty when not connected. */
    Optional<byte[]> webhookSecret(UUID tenantId);

    /** Creates the hosted order/QR for the exact amount; the gateway must refuse payment after {@code expiresAt}. */
    Order createOrder(UUID tenantId, UUID intentId, long amountMinor, String currency, String kind, Instant expiresAt);

    /** Asks the gateway for the state of an order (reconciliation of lost webhooks). */
    OrderState fetchOrder(UUID tenantId, String providerOrderId);

    /** Reads a verified webhook body. */
    Event parse(byte[] body);

    /**
     * FIN-021: asks the gateway to send {@code amountMinor} back to the payment {@code gatewayPaymentRef} (full or partial). Called
     * outside any DB transaction. The outcome arrives later as a signed refund.processed / refund.failed webhook whose gatewayRef
     * is the returned provider refund id. {@code refundId} is our gateway_refunds id: send it as the gateway's idempotency key and
     * refund receipt, so a retried call cannot refund twice and a webhook can name a refund whose answer we never got (FIN-021-D5).
     * Throws {@link RefundRefused} only when the gateway definitely refused; any other exception means the outcome is unknown.
     */
    default Refund refund(UUID tenantId, String gatewayPaymentRef, long amountMinor, String currency, UUID refundId) {
        throw new UnsupportedOperationException("refunds not supported by " + provider());
    }

    record Order(String providerOrderId, String url, String qrPayload) {
    }

    record OrderState(boolean paid, boolean failed, String gatewayRef) {
    }

    record Refund(String providerRefundId) {
    }

    /** The gateway refused the refund before accepting it: nothing was sent back. */
    class RefundRefused extends RuntimeException {
        public RefundRefused(String reason) {
            super(reason);
        }
    }

    /** type is one of payment.captured, order.paid, payment.failed, refund.processed, refund.failed (FIN-021: gatewayRef is then
     * the provider refund id, reason the gateway's failure text and refundRef the receipt we sent, i.e. our refund id); others are stored and ignored. */
    record Event(String eventId, String type, String providerOrderId, String gatewayRef, Long amountMinor, String reason, String refundRef) {
        public Event(String eventId, String type, String providerOrderId, String gatewayRef, Long amountMinor) {
            this(eventId, type, providerOrderId, gatewayRef, amountMinor, null, null);
        }

        public Event(String eventId, String type, String providerOrderId, String gatewayRef, Long amountMinor, String reason) {
            this(eventId, type, providerOrderId, gatewayRef, amountMinor, reason, null);
        }
    }
}

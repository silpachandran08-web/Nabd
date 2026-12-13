package com.nabd.hms.billing.gateway;

import java.time.LocalDate;
import java.util.List;

/**
 * FIN-019: the clinic's own payment gateway behind one port, so adapters are swappable per market (FRD SYS-08, DEP-03).
 * The clinic is the merchant of record; Nabd never holds funds and never sees card data (PCI SAQ-A: hosted links only).
 * Only the operations a story has needed are implemented by an adapter; the rest default to {@link GatewayException#unsupported}.
 */
public interface PaymentGateway {

    /** Key material the clinic pasted. toString never shows the secret. */
    record Credentials(String keyId, String keySecret) {
        @Override
        public String toString() {
            return "Credentials[keyId=" + (keyId == null ? null : "***") + "]";
        }
    }

    record PaymentLink(String id, String url) {
    }

    record Refund(String id, String status) {
    }

    /** FIN-020: where a hosted link/QR stands at the gateway; paymentRef is the gateway's payment id once paid. */
    record PayState(boolean paid, boolean failed, String paymentRef) {
    }

    record Settlement(String id, long amountMinor, String currency, LocalDate settledOn) {
    }

    /** FIN-022: one gateway entry. {@code amountMinor} is a positive magnitude for payment and refund (kind says the direction) and signed for an adjustment. */
    record SettlementLine(String gatewayRef, String kind, long amountMinor, long feeMinor, long taxMinor) {
    }

    /** FIN-022: one payout with its line items. net = gross - fees - tax on fees; gross = payments - refunds +/- adjustments. */
    record SettlementReport(String provider, String settlementId, LocalDate settledOn, String currency, long grossMinor, long feesMinor,
                            long taxOnFeesMinor, long netMinor, List<SettlementLine> lines) {
    }

    String provider();

    /** The currency of the market this adapter serves; the 1-unit test payment is made in it. */
    String currency();

    /** An adapter that is built but not yet switched on for any clinic (Tap/HyperPay wait for FIN-024). */
    default boolean enabled() {
        return true;
    }

    /** Cheap authenticated call; throws {@link GatewayException} (invalid_credentials / unavailable) when the keys do not work. */
    void verify(Credentials credentials);

    default PaymentLink createLink(Credentials credentials, long amountMinor, String currency, String reference, String description) {
        throw GatewayException.unsupported(provider());
    }

    default PaymentLink createQr(Credentials credentials, long amountMinor, String currency, String reference) {
        throw GatewayException.unsupported(provider());
    }

    /** FIN-020: a link the gateway stops accepting at {@code expiresAt}. Adapters that cannot expire links keep the plain call. */
    default PaymentLink createLink(Credentials credentials, long amountMinor, String currency, String reference, String description, java.time.Instant expiresAt) {
        return createLink(credentials, amountMinor, currency, reference, description);
    }

    /** FIN-020: a dynamic QR for the exact amount that closes at {@code expiresAt}; the link field of the result is the QR image/payload. */
    default PaymentLink createQr(Credentials credentials, long amountMinor, String currency, String reference, java.time.Instant expiresAt) {
        return createQr(credentials, amountMinor, currency, reference);
    }

    /** FIN-020: reconciliation read of a link or QR created by this adapter (no side effects). */
    default PayState fetchState(Credentials credentials, String orderId) {
        throw GatewayException.unsupported(provider());
    }

    default Refund refund(Credentials credentials, String paymentId, long amountMinor) {
        throw GatewayException.unsupported(provider());
    }

    default List<Settlement> fetchSettlements(Credentials credentials, LocalDate day) {
        throw GatewayException.unsupported(provider());
    }

    /** FIN-022: the payouts the gateway settled on {@code day} (a clinic day) with their line items. Read-only; called outside any DB transaction. */
    default List<SettlementReport> fetchSettlementReports(Credentials credentials, LocalDate day) {
        throw GatewayException.unsupported(provider());
    }

    default String createMandate(Credentials credentials, String customerRef, long maxAmountMinor, String currency) {
        throw GatewayException.unsupported(provider());
    }
}

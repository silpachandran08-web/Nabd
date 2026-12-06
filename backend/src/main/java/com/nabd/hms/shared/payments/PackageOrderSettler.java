package com.nabd.hms.shared.payments;

import java.util.UUID;

/**
 * COM-045: called by the payment-intent flow, inside its tenant transaction, when the gateway reports a package order's link paid.
 * Creates the package instance, the tax invoice and the payment, once: a second call for a settled order does nothing. The caller
 * stamps the gateway columns on the payment recorded under the idempotency key {@code "gw-" + intentId}.
 */
public interface PackageOrderSettler {

    void settle(UUID tenantId, UUID intentId, UUID orderId, long paidMinor, String currency, String gatewayRef);
}

package com.nabd.hms.shared.payments;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** COM-045: the payment link behind a package order (a FIN-020 payment intent of purpose 'package', paid by UPI link). */
public interface PackageLinkPort {

    record Link(UUID intentId, String url, Instant expiresAt) {
    }

    /** True when a payment gateway is connected for the clinic (read in the caller's tenant transaction). */
    boolean gatewayConnected(UUID tenantId);

    /**
     * Creates the gateway order and the intent for {@code orderId}. Called OUTSIDE any transaction (the gateway call is external);
     * it opens its own short tenant transactions. Repeating it for the same order returns the same open link.
     */
    Link create(UUID tenantId, UUID orderId, UUID patientId, long amountMinor, String currency);

    /** The link of an intent, in the caller's tenant transaction. */
    Optional<Link> find(UUID intentId);
}

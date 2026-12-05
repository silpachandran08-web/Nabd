package com.nabd.hms.nursing.api;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * CLN-048: what a specialty procedure session needs from nursing, which owns procedure orders and their signed consent (CLN-014).
 * Runs in the caller's tenant transaction.
 */
public interface ProcedureOrders {

    /** True when the clinic's charge catalogue has an active charge with this code. */
    boolean chargeActive(UUID tenantId, String chargeCode);

    /** The newest clinic-authored (not placeholder) English consent form for the charge code, if the clinic has one. */
    Optional<UUID> consentTemplateId(UUID tenantId, String chargeCode);

    /**
     * Completes the visit's open (ordered or prepped) order for the charge code and returns its id. 404 when the visit has no open
     * order for it; 409 CONSENT_REQUIRED when the order has no valid signed consent (missing or withdrawn): the CLN-014 rule.
     */
    UUID completeOpenOrder(UUID tenantId, UUID staffId, UUID queueEntryId, String chargeCode);

    /** CLN-054: an open order whose consent is not signed (or was withdrawn). */
    record PendingConsent(UUID orderId, UUID queueEntryId, UUID patientId, String chargeCode, String chargeName, Instant orderedAt) {
    }

    /** CLN-054: open (ordered or prepped) orders for these charge codes created at or after {@code since} with no valid signed consent. */
    List<PendingConsent> pendingConsents(UUID tenantId, Collection<String> chargeCodes, Instant since);
}

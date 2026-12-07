package com.nabd.hms.insurance.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * FIN-038 (DEC-31): the claim side of a market's claims middleware, next to {@link ClaimsGateway} (identity of the market and the payer
 * key) and FIN-037's pre-authorisation gateway: one adapter bean can implement all of them. The partner is swappable; the insurance
 * module finds the bean whose {@link #jurisdiction()} is the payer's market and never calls a middleware any other way. An adapter must
 * call the partner through shared.integration.ResilientHttpClient, read its credentials from the platform secret store and be
 * idempotent per {@link Submission#claimId()}. PHI goes only to the contracted partner under its DPA.
 */
public interface ClaimSubmissionGateway extends ClaimsGateway {

    /** One claim line: the charge code and the insurer's part of it. */
    record Line(String codeSystem, String code, long claimedMinor) {
    }

    /**
     * @param claimId our claims id: the partner's idempotency key
     * @param preauthExternalRef the partner reference of the approved pre-auth, null when the claim has none
     * @param payerIdentifier the payer's id for this market ({@link #payerIdentifierKey()})
     */
    record Submission(UUID claimId, String preauthExternalRef, String payerIdentifier, long claimedMinor, String currency,
                      List<UUID> documentIds, List<Line> lines) {
    }

    /** @param externalRef the partner's reference for the claim */
    record Submitted(String externalRef) {
    }

    /** The partner's current view of a claim; eventId dedupes a redelivered event, status is one of the claim statuses it can set. */
    record StatusUpdate(String eventId, String status, Long approvedMinor, String queryText) {
    }

    /** The partner (or its scrubber) refused the claim itself: retrying the same payload cannot succeed. */
    class Refused extends RuntimeException {
        public Refused(String reason) {
            super(reason);
        }
    }

    /** @throws Refused the payload was rejected (the claim becomes scrub_failed) @throws RuntimeException anything else means unavailable */
    Submitted submit(Submission submission);

    /** Sends the desk's answer to an insurer query for the claim {@code externalRef}. */
    void respond(String externalRef, String message);

    /** Asks the partner for the claim's current status; empty when nothing new. Used to catch up after a lost notification. */
    Optional<StatusUpdate> status(String externalRef);
}

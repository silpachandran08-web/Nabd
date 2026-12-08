package com.nabd.hms.insurance.api;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * FIN-037 (DEC-31): the cashless pre-authorisation side of a market's claims middleware (a FHIR Claim with use=preauthorization sent
 * through the certified partner, never a per-TPA portal). The partner is swappable: one bean per partner, found by the region's
 * {@code preauth_scheme}. An adapter must call the partner through shared.integration.ResilientHttpClient (timeouts, circuit breaker,
 * refused inside a DB transaction), read its credentials from the platform secret store, and be idempotent per {@link Submission#requestId()}.
 * PHI goes only to the contracted partner under its DPA.
 */
public interface PreauthGateway extends ClaimsGateway {

    /** The regions.preauth_scheme this adapter speaks. */
    String scheme();

    /** Path segment of the webhook URL and the value of preauth_requests.partner. */
    String partner();

    /** The HMAC-SHA256 key (hex of the raw body) the partner signs its webhooks with; empty when not configured. */
    Optional<byte[]> webhookSecret();

    /**
     * @param requestId our preauth_requests id: the partner's idempotency key
     * @param claim the FHIR Claim JSON
     * @param parentRef the partner reference of the original pre-auth when this is an enhancement, else null
     */
    record Submission(String requestId, String claim, String parentRef) {
    }

    /** @param externalRef the partner's reference for the request */
    record Submitted(String externalRef) {
    }

    enum Outcome { QUERIED, APPROVED, PARTIAL, REJECTED, EXPIRED }

    /**
     * An insurer decision as the partner reports it (webhook or poll). approvedAmount is in major units of {@code currency}
     * (null for QUERIED / REJECTED / EXPIRED); queryText is the insurer's question for QUERIED. eventId dedupes redeliveries.
     */
    record Decision(String eventId, String externalRef, Outcome outcome, BigDecimal approvedAmount, String currency, String queryText) {
    }

    /** The partner refused the request itself (validation): retrying the same payload cannot succeed. */
    class Refused extends RuntimeException {
        public Refused(String reason) {
            super(reason);
        }
    }

    /**
     * Sends a new pre-auth or an enhancement.
     * @throws Refused the partner rejected the payload
     * @throws RuntimeException anything else (timeout, 5xx, open circuit, not configured) means unavailable: the caller queues and retries
     */
    Submitted submit(Submission submission);

    /** Sends the desk's answer to an insurer query (its text and the FHIR Communication JSON) for the request {@code externalRef}. */
    void respond(String externalRef, String communication);

    /** Asks the partner for the current decision (reconciliation of lost webhooks); empty when nothing new. */
    Optional<Decision> status(String externalRef);

    /** Reads a webhook body whose signature was verified. @throws IllegalArgumentException when it cannot be read */
    Decision parse(byte[] body);
}

package com.nabd.hms.identity.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * IDC-059: the clinic's calls to the ABDM gateway as a HIU (same session, headers, 401 retry and breaker as every other ABDM call). The REQUEST-ID header is the
 * {@code requestId} the caller chose, because the gateway's asynchronous callback echoes it. Bodies carry ids, statuses and the patient's ABHA address (never
 * logged). Every method throws ApiException 503 'abdm-not-configured' / 'abdm-unavailable' when the gateway or the path is not configured or cannot be reached;
 * callers retry or record the failure, they never assume delivery.
 */
public interface AbdmHiuGateway {

    /** Starts a consent request at the HIE-CM; the answer (the consent request id) comes to the on-init callback. */
    void requestConsent(UUID requestId, String hiuId, String patientAbhaAddress, String requesterName, String purposeCode, List<String> hiTypes, Instant from, Instant to,
                        Instant dataEraseAt);

    /** Asks for the granted artefact; the answer comes to the on-fetch callback. */
    void fetchConsent(UUID requestId, String consentId);

    /** Asks the HIPs for the data under a granted consent; the receipt comes to the on-request callback and the data to the data-push URL. */
    void requestHealthInformation(UUID requestId, String consentId, Instant from, Instant to, String publicKey, String nonce, Instant keyExpiry);

    /** The answer to a consent notification (granted, denied, expired, revoked). */
    void acknowledgeConsentNotification(String requestId, String consentRequestId, List<String> consentIds);
}

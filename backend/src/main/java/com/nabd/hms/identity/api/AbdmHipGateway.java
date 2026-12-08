package com.nabd.hms.identity.api;

import java.util.List;

/**
 * IDC-058: the clinic's answers to the ABDM gateway as a HIP (same session, headers, 401 retry and breaker as every other ABDM call). Bodies carry
 * ids, statuses and counts, never a patient value. Every method throws ApiException 503 'abdm-not-configured' / 'abdm-unavailable' when the gateway
 * or the path is not configured or cannot be reached; callers retry or record the failure, they never assume delivery.
 */
public interface AbdmHipGateway {

    /** The answer to a consent notification: {@code accepted} false when the clinic could not mirror it. */
    void acknowledgeConsent(String requestId, String consentId, boolean accepted);

    /** The answer to a health-information request: ACKNOWLEDGED, or an error when the clinic refuses it. */
    void acknowledgeHealthInformationRequest(String requestId, String transactionId, boolean accepted);

    /** After the data push: tells the gateway (and so the HIU) whether the transfer happened. */
    void notifyTransfer(String consentId, String transactionId, String hipId, boolean transferred, List<String> careContextReferences, String description);
}

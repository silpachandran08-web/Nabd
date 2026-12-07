package com.nabd.hms.shared.notify;

import java.util.UUID;

/**
 * The single way to ask for a patient/staff message (COM-004). Call inside your own @Transactional business method: the
 * request row and its outbox event commit with your write or not at all. Uses the bound tenant.
 */
public interface NotificationPort {

    /**
     * @throws com.nabd.hms.common.ApiException 422 TEMPLATE_NOT_SENDABLE when the tenant has no approved template for the
     *         purpose in the request's language (thrown in the caller's transaction, so the caller's write rolls back)
     */
    NotificationOutcome request(NotificationRequest request);

    /** Cancels pending requests about a subject (appointment cancelled or moved); late consumers get 410 SUBJECT_GONE.
     * @return how many requests were cancelled */
    int cancelBySubject(String subjectType, UUID subjectId, CancelReason reason);

    /** COM-044: the request an in-process WhatsApp message was sent for (status events from the Comms Gateway carry requestId themselves). */
    default java.util.Optional<UUID> requestOfMessage(UUID messageId) {
        return java.util.Optional.empty();
    }

    /** ADM-051-D1: where the message about a subject stands: "sent" once the provider took it, "failed" once it gave up (or the
     * request was cancelled or blocked), else "pending". */
    default String sendState(String subjectType, UUID subjectId) {
        return "sent";
    }

    /** IDC-014: does this clinic have an approved template for the purpose? Lets an event consumer skip quietly instead of failing. */
    default boolean sendable(NotificationPurpose purpose, String language) {
        return true;
    }

    /** CLN-048: has a request whose dedupe key starts with the prefix already been made? Lets a redelivered event skip work done before the request. */
    default boolean requested(String dedupeKeyPrefix) {
        return false;
    }
}

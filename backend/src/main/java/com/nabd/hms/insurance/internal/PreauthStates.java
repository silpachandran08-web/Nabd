package com.nabd.hms.insurance.internal;

import com.nabd.hms.insurance.api.PreauthGateway.Outcome;

import java.util.Map;
import java.util.Set;

/** FIN-037: the pre-auth state machine (pure). draft = not yet accepted by the partner (queued, or a queued resubmission after a query). */
final class PreauthStates {

    static final Set<String> OPEN = Set.of("draft", "submitted", "queried");
    static final Set<String> APPROVED = Set.of("approved", "partially_approved");
    static final Set<String> ALL = Set.of("draft", "submitted", "queried", "approved", "partially_approved", "rejected", "cancelled", "expired");

    private static final Map<String, Set<String>> NEXT = Map.of(
            "draft", Set.of("submitted", "cancelled"),
            "submitted", Set.of("queried", "approved", "partially_approved", "rejected", "expired", "cancelled"),
            "queried", Set.of("draft", "approved", "partially_approved", "rejected", "expired", "cancelled"),
            "approved", Set.of(), "partially_approved", Set.of(), "rejected", Set.of(), "cancelled", Set.of(), "expired", Set.of());

    private PreauthStates() {
    }

    static boolean allowed(String from, String to) {
        return NEXT.getOrDefault(from, Set.of()).contains(to);
    }

    /** The status an insurer outcome leads to: an approval below the requested amount is a partial approval. */
    static String forOutcome(Outcome o, long requestedMinor, Long approvedMinor) {
        return switch (o) {
            case QUERIED -> "queried";
            case REJECTED -> "rejected";
            case EXPIRED -> "expired";
            case PARTIAL -> "partially_approved";
            case APPROVED -> approvedMinor != null && approvedMinor < requestedMinor ? "partially_approved" : "approved";
        };
    }

    /** Whether the outcome carries an approved amount the request cannot be stored without. */
    static boolean needsAmount(Outcome o) {
        return o == Outcome.APPROVED || o == Outcome.PARTIAL;
    }

    /** Whether the status is a final insurer decision that other modules hear about. */
    static boolean decided(String status) {
        return APPROVED.contains(status) || "rejected".equals(status);
    }
}

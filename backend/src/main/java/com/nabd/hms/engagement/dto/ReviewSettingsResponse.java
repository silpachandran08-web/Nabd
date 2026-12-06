package com.nabd.hms.engagement.dto;

import java.time.Instant;

/** COM-056: the clinic's review-request settings. */
public record ReviewSettingsResponse(String googleReviewUrl, int delayMinutes, int capMonths, Gating gating) {

    public record Gating(boolean enabled, Instant riskAcknowledgedAt) {
    }
}

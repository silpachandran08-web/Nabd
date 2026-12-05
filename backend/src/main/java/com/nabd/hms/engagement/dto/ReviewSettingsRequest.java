package com.nabd.hms.engagement.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;

/** COM-056: PUT /v1/setup/review-settings. A blank googleReviewUrl clears the link (nothing is sent). Gating stays off unless the owner acknowledges the risk text. */
public record ReviewSettingsRequest(@Size(max = 500) String googleReviewUrl, @NotNull Integer delayMinutes, @NotNull Integer capMonths,
                                    @NotNull @Valid Gating gating) {

    public record Gating(boolean enabled, Instant riskAcknowledgedAt) {
    }
}

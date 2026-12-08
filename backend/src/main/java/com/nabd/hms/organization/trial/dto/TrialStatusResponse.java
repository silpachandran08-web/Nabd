package com.nabd.hms.organization.trial.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * status: the subscription's (trialing, active, free, cancelled ...) or "none" before the platform started one. blockers: dpa, plan.
 * readOnlyReason: "trial_expired" while an unconverted trial has ended (the clinic is read-only; exportUntil is the last day to export);
 * null otherwise, including a converted clinic that lapsed (it keeps read access with no end).
 */
public record TrialStatusResponse(String status, Instant endsAt, Integer daysLeft, List<String> blockers, TrialConversion conversion,
                                  String readOnlyReason, Instant exportUntil) {

    @Schema(name = "TrialConversion")
    public record TrialConversion(UUID jobId, String status, long syntheticRowsDeleted) {
    }
}

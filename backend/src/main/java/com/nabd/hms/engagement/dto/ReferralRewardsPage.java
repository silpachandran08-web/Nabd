package com.nabd.hms.engagement.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** COM-059: the referrer table on owner.growth. reason is MONTHLY_CAP_REACHED for a capped row, else null. */
@Schema(name = "ReferralRewardsPage")
public record ReferralRewardsPage(List<Row> items, int total) {

    @Schema(name = "ReferralRewardRow")
    public record Row(UUID attributionId, String referrerName, String code, String status, String reason, Instant createdAt, Instant qualifiedAt) {
    }
}

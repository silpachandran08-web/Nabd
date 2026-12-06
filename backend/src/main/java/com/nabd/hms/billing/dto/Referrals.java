package com.nabd.hms.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** FIN-034: referral sources, the revenue-by-referrer report and the compliance-flagged referral-fee rules. Money is minor units. */
public final class Referrals {

    private Referrals() {
    }

    @Schema(name = "ReferralSource")
    public record Source(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String kind,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name, String externalDoctorRef, boolean active) {
    }

    @Schema(name = "ReferralSourceRequest")
    public record SourceRequest(@NotNull @Pattern(regexp = "doctor|patient|camp|online|other") String kind, @NotBlank @Size(max = 120) String name,
                                @Size(max = 80) String externalDoctorRef) {
    }

    @Schema(name = "ReferralSourceList")
    public record SourceList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Source> items) {
    }

    /** feeMinor is present only where the market's referral_fees_allowed flag is on and the referrer has a rule. */
    @Schema(name = "ReferralReportItem")
    public record ReportItem(UUID referrerId, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String source, String referrerName, long visits,
                             long revenueMinor, Long feeMinor) {
    }

    @Schema(name = "ReferralReport")
    public record Report(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ReportItem> items) {
    }

    @Schema(name = "ReferralFeeRuleRequest")
    public record FeeRuleRequest(BigDecimal percent, Long fixedMinor) {
    }

    @Schema(name = "ReferralFeeRule")
    public record FeeRule(UUID referrerId, BigDecimal percent, Long fixedMinor) {
    }

    @Schema(name = "ReferralFeeRuleList")
    public record FeeRuleList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<FeeRule> items) {
    }

    /** One referrer's fee on a statement's period (separate section; only where the flag is on). */
    @Schema(name = "PayoutReferralFee")
    public record FeeLine(UUID referrerId, String referrerName, long visits, long revenueMinor, long feeMinor) {
    }
}

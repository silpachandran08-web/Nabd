package com.nabd.hms.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** FIN-033: revenue-share rules and monthly payout statements. Money is minor units; percent is 0 to 100. */
public final class Payouts {

    private Payouts() {
    }

    /** scope head = a charge code (ref), category = a charge category (ref), all = every line. Exactly one of percent and fixedMinor
     * (fixed is per unit of the service). basis: collected (default in the UI) or billed. */
    @Schema(name = "PayoutRule")
    public record Rule(UUID id, @NotBlank String scope, String ref, @NotBlank String basis, BigDecimal percent, Long fixedMinor,
                       @NotNull LocalDate effectiveFrom, LocalDate effectiveTo) {
    }

    @Schema(name = "PayoutRulesRequest")
    public record RulesRequest(@NotNull @Valid List<Rule> rules) {
    }

    @Schema(name = "PayoutRulesResponse")
    public record RulesResponse(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Rule> rules) {
    }

    @Schema(name = "PayoutGenerateRequest")
    public record GenerateRequest(@NotBlank String month) {
    }

    @Schema(name = "PayoutAdjustment")
    public record Adjustment(@NotNull Long amountMinor, @NotBlank String reason) {
    }

    @Schema(name = "PayoutApproveRequest")
    public record ApproveRequest(@Valid List<Adjustment> adjustments) {
    }

    @Schema(name = "PayoutStatementSummary")
    public record Statement(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id, UUID doctorId, String doctorName,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String period,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status,
                            long grossMinor, long shareMinor, long adjustmentsMinor, long payableMinor, String currency,
                            Instant approvedAt) {
    }

    @Schema(name = "PayoutStatementLine")
    public record Line(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String kind, String invoiceNumber, String chargeCode,
                       String chargeName, long basisMinor, long shareMinor, UUID ruleId) {
    }

    @Schema(name = "PayoutStatementAdjustment")
    public record AdjustmentItem(long amountMinor, String reason, Instant createdAt) {
    }

    @Schema(name = "PayoutStatementDetail")
    public record Detail(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) Statement statement, List<Line> lines, List<AdjustmentItem> adjustments,
                         List<Referrals.FeeLine> referralFees) {
    }

    @Schema(name = "PayoutStatementList")
    public record ListResponse(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Statement> items, String nextCursor) {
    }
}

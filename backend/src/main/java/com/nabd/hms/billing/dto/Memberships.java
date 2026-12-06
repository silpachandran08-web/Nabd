package com.nabd.hms.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** FIN-031: membership plans (booking and check-in convenience plans), enrolments and per-member usage. Money is minor units. */
public final class Memberships {

    private Memberships() {
    }

    /** head = the price-list charge code or category the entitlement covers (e.g. CONS or Consultation); total = units per period, shared by all members. */
    @Schema(name = "MembershipEntitlement")
    public record Entitlement(@NotBlank @Size(max = 40) String code, @NotBlank @Size(max = 60) String head, int total) {
    }

    /** percent off the lines whose charge code or category is head. */
    @Schema(name = "MembershipDiscount")
    public record MemberDiscount(@NotBlank @Size(max = 60) String head, BigDecimal percent) {
    }

    @Schema(name = "MembershipPlanRequest")
    public record PlanRequest(@NotBlank @Size(max = 120) String name, @NotNull @Pattern(regexp = "monthly|annual") String period,
                              @NotNull Long priceMinor, @Valid List<Entitlement> entitlements, @Valid List<MemberDiscount> memberDiscounts,
                              @NotNull Integer maxMembers) {
    }

    @Schema(name = "MembershipPlanOnSaleRequest")
    public record OnSaleRequest(@Size(max = 120) String wordingReviewRef) {
    }

    @Schema(name = "MembershipPlan")
    public record Plan(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
                       @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String period, long priceMinor, String currency,
                       List<Entitlement> entitlements, List<MemberDiscount> memberDiscounts, int maxMembers,
                       @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status, String wordingReviewRef) {
    }

    @Schema(name = "MembershipPlanList")
    public record PlanList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Plan> items) {
    }

    @Schema(name = "MembershipEnrolmentRequest")
    public record EnrolRequest(@NotNull UUID planId, @NotNull UUID holderPatientId, @Valid List<UUID> memberPatientIds) {
    }

    @Schema(name = "MembershipEnrolment")
    public record Enrolment(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id, UUID planId, UUID holderPatientId, List<UUID> memberPatientIds,
                            LocalDate periodStart, LocalDate periodEnd, String status, UUID invoiceId) {
    }

    @Schema(name = "MembershipMemberUsage")
    public record ByMember(UUID patientId, int used) {
    }

    @Schema(name = "MembershipEntitlementUsage")
    public record EntitlementUsage(String code, int used, int total, boolean exhausted, List<ByMember> byMember) {
    }

    @Schema(name = "MembershipUsage")
    public record Usage(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID enrolmentId, String status, LocalDate periodEnd,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<EntitlementUsage> entitlements) {
    }
}

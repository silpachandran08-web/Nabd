package com.nabd.hms.lab;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** PHL-058: the referrals report and the per-doctor sharing settings. */
final class LabReferralDtos {

    private LabReferralDtos() {
    }

    @Schema(name = "LabReferralRow")
    public record ReferralRow(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID doctorId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name, String regNo,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean shareReports, String email, String phone,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int orders,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int tests,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal revenue) {
    }

    /** from and to are clinic-local days, both included. revenue is the list price of the tests (before discount and tax). */
    @Schema(name = "LabReferralReport")
    public record ReferralReport(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate from,
                                 @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate to,
                                 @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ReferralRow> rows,
                                 @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int totalOrders,
                                 @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int totalTests,
                                 @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal totalRevenue) {
    }

    /** email and phone may be empty (cleared); with sharing on, at least one is needed. */
    @Schema(name = "LabReferrerSharingRequest")
    public record SharingRequest(@NotNull Boolean shareReports,
                                 @Size(max = 160) @Email String email,
                                 @Size(max = 20) @Pattern(regexp = "^$|^\\+?[0-9 ()-]{7,20}$") String phone) {
    }

    @Schema(name = "LabReferrerSharing")
    public record Sharing(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID doctorId,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean shareReports, String email, String phone) {
    }
}

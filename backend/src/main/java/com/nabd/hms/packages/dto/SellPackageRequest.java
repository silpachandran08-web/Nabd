package com.nabd.hms.packages.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record SellPackageRequest(
        @NotNull UUID patientId,
        @NotNull UUID packageId,
        /* Required for a full-payment sale; an instalment sale takes the method when each instalment is collected. */
        String paymentMethod,
        /* COM-044: the doctor-set days between sessions; the patient is nudged to book the next one. Optional. */
        @Min(1) @Max(365) Integer nudgeIntervalDays,
        /* FIN-026: 'full' (default) or 'instalments'. */
        @Pattern(regexp = "full|instalments") String paymentPlan,
        @Min(2) @Max(4) Integer instalments,
        @Min(1) @Max(90) Integer intervalDays
) {
}

package com.nabd.hms.lab;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PHL-048: pathologist validation and amendment. pin is the validator's own PIN (the signature step-up). */
public final class LabValidationDtos {

    private LabValidationDtos() {
    }

    static final String PIN = "^[0-9]{4,8}$";

    /** resultIds: the entered results of this sample to validate (all of them for a whole-sample validation). */
    @Schema(name = "LabValidationRequest")
    public record ValidationRequest(@NotEmpty @Size(max = 100) List<@NotNull UUID> resultIds,
                                    @Size(max = 500) @Pattern(regexp = LabDtos.TEXT) String comment,
                                    @NotBlank @Pattern(regexp = PIN) String pin) {
    }

    /** The results now validated and released; selfValidated: the validator also entered one of them (single-person mode). */
    @Schema(name = "LabValidated")
    public record Validated(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<UUID> resultIds,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean selfValidated) {
    }

    /** value for a numeric test, valueText for a text one; reason (for example 'haemolysed sample') is kept with the new version. */
    @Schema(name = "LabAmendmentRequest")
    public record AmendmentRequest(@Digits(integer = 12, fraction = 6) BigDecimal value,
                                   @Size(max = 200) @Pattern(regexp = LabDtos.TEXT) String valueText,
                                   @NotBlank @Size(max = 500) @Pattern(regexp = LabDtos.TEXT) String reason,
                                   @NotBlank @Pattern(regexp = PIN) String pin) {
    }

    /** version: the result's new current version; the earlier ones stay in lab_result_versions. */
    @Schema(name = "LabAmended")
    public record Amended(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int version,
                          String flag) {
    }

    /** One result awaiting validation. flag: N, L, H or C (critical); qcStatus: passed, failed or none (no QC run for the analyte). ownEntry: the caller entered it. */
    @Schema(name = "LabValidationResult")
    public record QueueResult(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String testCode,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String testName,
                              BigDecimal value, String valueText, String unit, String flag,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean deltaFlag,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean calculated,
                              String comment,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String qcStatus,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean ownEntry,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "entered, released or amended") String status) {
    }

    /** A sample with entered results, most urgent first. patientId is for the PHI read audit. */
    @Schema(name = "LabValidationSample")
    public record QueueSample(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID sampleId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String accession,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String priority,
                              Instant collectedAt,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<QueueResult> results) {
    }

    /** singlePersonValidation: the lab lets the person who entered a result validate it too (flagged in the audit row). */
    @Schema(name = "LabValidationQueue")
    public record Queue(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<QueueSample> samples,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean singlePersonValidation) {
    }
}

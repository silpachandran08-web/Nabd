package com.nabd.hms.lab;

import com.nabd.hms.lab.LabRangeDtos.RangeBand;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PHL-047: result entry. Numbers are in the test's own unit (lab_tests.unit). */
public final class LabResultDtos {

    private LabResultDtos() {
    }

    /** value for a numeric test, valueText for a text or option test (urine colour); one of them is needed. comment: required beyond the measurable range. */
    @Schema(name = "LabResultEntry")
    public record Entry(@NotNull UUID orderItemId,
                        @Digits(integer = 12, fraction = 6) BigDecimal value,
                        @Size(max = 200) @Pattern(regexp = LabDtos.TEXT) String valueText,
                        @Size(max = 500) @Pattern(regexp = LabDtos.TEXT) String comment) {
    }

    @Schema(name = "LabResultsRequest")
    public record ResultsRequest(@NotEmpty @Size(max = 100) List<@NotNull @Valid Entry> results) {
    }

    /** flag: N, L, H or C; null when the test has no reference band for this patient. calculated: computed on save, not typed. */
    @Schema(name = "LabResultSaved")
    public record Saved(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderItemId,
                        BigDecimal value, String valueText, String flag,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean deltaFlag,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean calculated,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int rangeVersion) {
    }

    @Schema(name = "LabResultsSaved")
    public record ResultsSaved(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Saved> results) {
    }

    /** One earlier result of the same patient and test, newest first. */
    @Schema(name = "LabResultPoint")
    public record Point(BigDecimal value, String valueText, String flag, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant at) {
    }

    /** What is saved for an order item; null on a row means nothing is entered yet. */
    @Schema(name = "LabResultCurrent")
    public record Current(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id, BigDecimal value, String valueText, String flag,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean deltaFlag,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean calculated,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status, String comment) {
    }

    /** range: the band that fits this patient now (null when none); rangeVersion 0 = the test has no ranges. calculation: set for a calculated test, which is not typed. */
    @Schema(name = "LabResultRow")
    public record Row(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderItemId,
                      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID testId,
                      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String code,
                      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
                      String unit, Integer decimals, String calculation,
                      BigDecimal measurableLow, BigDecimal measurableHigh, BigDecimal deltaLimitAbs, BigDecimal deltaLimitPct, Integer deltaWindowDays,
                      RangeBand range, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int rangeVersion,
                      Current current, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Point> history) {
    }

    /** The entry grid of one sample: its tests, with range, previous values and what is saved. patientId is for the PHI read audit. */
    @Schema(name = "LabResultSheet")
    public record Sheet(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID sampleId,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String accession,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String sampleStatus,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderId,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Row> rows) {
    }

    /** A result as the doctor or lab sees it. Staff outside the lab only ever get released ones (404 otherwise). */
    @Schema(name = "LabResultDetail")
    public record Detail(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderItemId,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID testId,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String code,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
                         String unit, BigDecimal value, String valueText, String flag,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean deltaFlag,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean calculated,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status, String comment,
                         RangeBand range, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int rangeVersion,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Point> history) {
    }

    /** Every limit is optional; a null clears it. delta limits apply only with deltaWindowDays. calculation: LDL_FRIEDEWALD, EGFR_CKD_EPI or AG_RATIO. */
    @Schema(name = "LabResultRules")
    public record Rules(@DecimalMin(value = "0", inclusive = false) @Digits(integer = 9, fraction = 6) BigDecimal deltaLimitAbs,
                        @DecimalMin(value = "0", inclusive = false) @Digits(integer = 9, fraction = 6) BigDecimal deltaLimitPct,
                        @jakarta.validation.constraints.Min(1) @jakarta.validation.constraints.Max(3650) Integer deltaWindowDays,
                        @Digits(integer = 9, fraction = 6) BigDecimal measurableLow,
                        @Digits(integer = 9, fraction = 6) BigDecimal measurableHigh,
                        @Pattern(regexp = "^(LDL_FRIEDEWALD|EGFR_CKD_EPI|AG_RATIO)$") String calculation) {
    }
}

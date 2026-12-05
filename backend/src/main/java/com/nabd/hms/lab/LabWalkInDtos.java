package com.nabd.hms.lab;

import com.nabd.hms.lab.LabOrderDtos.ItemRequest;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** PHL-057: the lab front desk's walk-in. */
final class LabWalkInDtos {

    private LabWalkInDtos() {
    }

    /** A new patient needs only these four; the age becomes a year of birth. confirmedNotDuplicate: the desk saw the phone matches and this is someone else. */
    @Schema(name = "LabWalkInNewPatient")
    public record NewPatient(@NotBlank @Size(max = 120) @Pattern(regexp = LabDtos.TEXT) String name,
                             @NotBlank @Size(max = 20) @Pattern(regexp = LabDtos.TEXT) String phone,
                             @NotNull @Min(0) @Max(120) Integer ageYears,
                             @NotNull @Pattern(regexp = "male|female|other") String gender,
                             Boolean confirmedNotDuplicate) {
    }

    /** The referring doctor as typed: an id picked from the suggestions, or a name (and optionally a registration number) matched or created. */
    @Schema(name = "LabWalkInReferrer")
    public record Referrer(UUID id, @Size(max = 120) @Pattern(regexp = LabDtos.TEXT) String name, @Size(max = 40) @Pattern(regexp = LabDtos.TEXT) String regNo) {
    }

    @Schema(name = "LabWalkInPayment")
    public record Payment(@NotNull @Pattern(regexp = "cash|card|upi|other") String method,
                          @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) BigDecimal amount,
                          @Size(max = 100) @Pattern(regexp = LabDtos.TEXT) String reference) {
    }

    /** Exactly one of patientId (a returning patient) and newPatient. shareWithReferrer: the patient agreed (at the desk) that the referring doctor receives the report; absent = no (PHL-058). payments, when given, must add up to the invoice total; one payment without an amount takes the whole bill. */
    @Schema(name = "LabWalkInRequest")
    public record WalkInRequest(UUID patientId, @Valid NewPatient newPatient, @Valid Referrer referrer, Boolean shareWithReferrer,
                                @NotEmpty @Size(max = 30) List<@NotNull @Valid ItemRequest> items,
                                @Size(max = 4) List<@NotNull @Valid Payment> payments) {
    }

    /** accessionsPending: the samples (one per container) the lab still has to draw and label. */
    @Schema(name = "LabWalkInPlaced")
    public record WalkInPlaced(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderId,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String reference,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID invoiceId,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String invoiceNumber,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal total,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String currency,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                               UUID referringDoctorId,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int accessionsPending) {
    }

    @Schema(name = "LabWalkInPatient")
    public record PatientMatch(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String mrn,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String gender,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int ageYears) {
    }

    @Schema(name = "LabWalkInPatients")
    public record PatientMatches(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<PatientMatch> matches) {
    }

    @Schema(name = "LabReferringDoctor")
    public record ReferrerHit(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name, String regNo) {
    }

    @Schema(name = "LabReferringDoctors")
    public record ReferrerHits(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ReferrerHit> referrers) {
    }
}

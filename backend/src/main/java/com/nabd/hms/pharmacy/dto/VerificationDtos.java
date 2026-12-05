package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PHL-017: the pharmacist's verification before an in-house dispense. lineRef = the prescription item; itemId = the stocked item to be dispensed (after any substitution). */
public final class VerificationDtos {

    private VerificationDtos() {
    }

    @Schema(name = "PharmacyVerificationLine")
    public record Line(@NotNull UUID lineRef, @NotNull UUID itemId) {
    }

    @Schema(name = "PharmacyVerificationCheckRequest")
    public record CheckRequest(@NotEmpty @Valid @Size(max = 50) List<Line> lines) {
    }

    /** decision ok = nothing needs a decision on this line; override = dispense anyway, reason mandatory; refuse = this line is not dispensed, reason mandatory. itemId is required unless refusing. */
    @Schema(name = "PharmacyLineDecision")
    public record LineDecision(@NotNull UUID lineRef, UUID itemId, @NotNull @Pattern(regexp = "ok|override|refuse") String decision, @Size(max = 500) String reason) {
    }

    @Schema(name = "PharmacyVerificationRequest")
    public record Request(@NotEmpty @Valid @Size(max = 50) List<LineDecision> lineDecisions) {
    }

    /** requiresDecision: the line cannot be dispensed without an override reason (or is refused). */
    @Schema(name = "PharmacyVerificationAlert")
    public record Alert(UUID lineRef, String code, String kind, String severity, String message, boolean requiresDecision) {
    }

    @Schema(name = "PharmacyVerificationCheck")
    public record Check(List<Alert> alerts) {
    }

    @Schema(name = "PharmacyVerificationResult")
    public record Result(UUID verificationId, List<Alert> alerts, UUID verifiedBy, Instant verifiedAt) {
    }

    /** A line a pharmacist refused, for the prescriber (in-app; the reason is the pharmacist's text, never sent over WhatsApp). */
    @Schema(name = "PharmacyLineRefusal")
    public record Refusal(UUID worklistEntryId, UUID prescriptionId, UUID lineRef, String alertCode, String reason, UUID refusedBy, Instant refusedAt) {
    }
}

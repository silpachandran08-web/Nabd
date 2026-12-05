package com.nabd.hms.clinical.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;
import java.util.UUID;

/** CLN-027 adherence-aid shapes: did the patient buy the last prescription, and roughly where. Never a pharmacy name. */
public final class RxPurchaseDtos {

    private RxPurchaseDtos() {
    }

    /** bought: all | some | none. where (optional, not allowed with none): this_clinic | other_pharmacy | online | unknown. source: desk (bot is reserved for the WhatsApp flow). */
    @Schema(name = "RxPurchaseReportRequest")
    public record Request(@NotBlank @Pattern(regexp = "all|some|none") String bought,
                          @Pattern(regexp = "this_clinic|other_pharmacy|online|unknown") String where,
                          @NotBlank @Pattern(regexp = "desk|bot") String source) {
    }

    @Schema(name = "RxPurchaseReportResponse")
    public record Recorded(Instant recordedAt) {
    }

    /** A recorded answer as the doctor and the desk see it. */
    @Schema(name = "RxPurchaseReport")
    public record Report(UUID prescriptionId, String bought, String where, String source, Instant recordedAt) {
    }

    /** askable false = no adherence consent or no signed prescription: the desk shows no question. report null = not asked yet. */
    @Schema(name = "RxPurchaseQuestion")
    public record Question(boolean askable, UUID prescriptionId, Instant signedAt, Report report) {
    }

    /** Percentages (0-100, one decimal) of the answers recorded in the period. No patient, no prescription, no pharmacy. */
    @Schema(name = "RxPurchaseAggregate")
    public record Aggregate(int total, double allPct, double somePct, double nonePct, double thisClinicPct, double otherPharmacyPct,
                            double onlinePct, double unknownPct) {
    }
}

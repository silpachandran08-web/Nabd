package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** PHL-037: the review inbox of offline-sync conflicts. */
public final class SyncConflictDtos {

    private SyncConflictDtos() {
    }

    /** @param type oversold, price_changed, expired_batch, rx_unlinked, rx_already_dispensed or unverified_licence; @param severity high, medium or low;
     *  @param suggestedAction count_shelf, review_price_list, quarantine_batch, attest_prescription or review_prescription;
     *  @param details item codes, quantities and prices only; @param dueAt when the pharmacist must have attested (rx_unlinked: 24 hours), null otherwise;
     *  @param overdue open and past dueAt */
    @Schema(name = "SyncConflict")
    public record Conflict(UUID id, UUID invoiceId, String invoiceNumber, String type, String severity, String status, String suggestedAction,
                           Map<String, Object> details, Instant raisedAt, Instant dueAt, boolean overdue, UUID resolvedBy, Instant resolvedAt,
                           String resolution, String resolutionNote) {
    }

    /** @param openCount all open conflicts of the clinic (the inbox badge), whatever the filter */
    @Schema(name = "SyncConflictPage")
    public record Page(List<Conflict> items, String nextCursor, int openCount) {
    }

    /** @param resolution what was done: counted (shelf counted), acknowledged, attested (the pharmacist attests the sale) or other */
    @Schema(name = "SyncConflictResolveRequest")
    public record ResolveRequest(@NotBlank @Pattern(regexp = "counted|acknowledged|attested|other") String resolution,
                                 @NotBlank @Size(min = 3, max = 500) String note) {
    }
}

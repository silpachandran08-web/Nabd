package com.nabd.hms.clinical.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** CLN-015: the doctor's results inbox. flag is normal, abnormal or critical; status is new, reviewed or critical_acknowledged. */
public final class ResultsInboxDtos {

    private ResultsInboxDtos() {
    }

    /** ackDueAt is the lab's critical-value deadline (PHL-050) and only on a critical result still to acknowledge. */
    @Schema(name = "Cln015ResultItem")
    public record Item(UUID id, UUID patientId, String patient, String sourceKind, String test, String value, String flag, String status,
                       Instant releasedAt, Instant ackDueAt, boolean addToNextVisit, Instant messagedAt) {
    }

    @Schema(name = "Cln015ResultsPage")
    public record Page(List<Item> items, String nextCursor, int newCount, int criticalCount) {
    }

    @Schema(name = "Cln015AcknowledgeRequest")
    public record AcknowledgeRequest(@NotNull @Pattern(regexp = "reviewed|critical_acknowledged") String outcome,
                                     @Size(max = 500) String readBack, Boolean addToNextVisit) {
    }

    @Schema(name = "Cln015AcknowledgeResponse")
    public record AcknowledgeResponse(String status, Instant acknowledgedAt) {
    }

    @Schema(name = "Cln015MessageRequest")
    public record MessageRequest(@NotBlank @Size(max = 1000) String text, @Size(max = 10) @Pattern(regexp = "[a-z]{2,3}(-[A-Za-z]{2,4})?") String lang) {
    }

    @Schema(name = "Cln015MessageResponse")
    public record MessageResponse(UUID notificationId) {
    }

    /** A reviewed result the doctor asked to see at the patient's next visit (shown in that visit's summary). */
    @Schema(name = "Cln015ResultAgendaItem")
    public record AgendaItem(UUID reviewId, String test, String flag, Instant releasedAt) {
    }
}

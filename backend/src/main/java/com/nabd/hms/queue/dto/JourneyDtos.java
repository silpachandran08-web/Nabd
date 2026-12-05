package com.nabd.hms.queue.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** ACC-020: journey templates (ordered stations of one visit) and the per-station view of a visit. Ids, labels and times only. */
public final class JourneyDtos {
    private JourneyDtos() {
    }

    /** medianSeconds and p80Seconds are the owner's own service-time figures for the station; both or neither. */
    public record StationWrite(@NotBlank @Pattern(regexp = "[a-z_]{2,30}") String kind, @Size(max = 60) String name, @NotNull UUID departmentId,
                               boolean optional, @Min(60) @Max(14400) Integer medianSeconds, @Min(60) @Max(14400) Integer p80Seconds) {
    }

    public record TemplateWrite(@NotBlank @Pattern(regexp = "[a-z0-9_-]{2,40}") String code, @NotBlank @Size(max = 80) String name,
                                @NotNull @Size(min = 1, max = 8) List<@Valid StationWrite> stations) {
    }

    public record TemplateCreated(UUID id, int version) {
    }

    public record TemplateResponse(UUID id, String code, String name, int version, List<StationWrite> stations) {
    }

    public record AttachRequest(@NotNull UUID templateId) {
    }

    public record CompleteRequest(@NotBlank String expectedStatus) {
    }

    public record CompleteResponse(QueueEntryResponse closedLeg, QueueEntryResponse nextLeg) {
    }

    /** status: pending (not reached), done, or the leg's queue status. p50At/p80At are null once done or when no figure can be given. */
    public record StationView(int seq, String name, String kind, boolean optional, String status, Instant p50At, Instant p80At) {
    }

    /** completeP50At/completeP80At: the whole-visit estimate (conservative: the last station's p80 plus its p80 service time). */
    public record JourneyView(List<StationView> stations, Instant completeP50At, Instant completeP80At) {
    }
}

package com.nabd.hms.engagement.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** COM-058: the complaints queue shapes. The list never carries the complaint text; the detail does, to a caller holding inbox:view. */
public final class ComplaintDtos {

    private ComplaintDtos() {
    }

    @Schema(name = "Com058ComplaintCreated")
    public record Created(UUID id, String complaintRef, int level, Instant slaDueAt) {
    }

    @Schema(name = "Com058ComplaintItem")
    public record Item(UUID id, String complaintRef, String category, String channel, int level, String status, boolean privacy, UUID patientId, String patientName,
                       UUID assignedStaffId, String assignedStaffName, Instant slaDueAt, Instant statutoryDueAt, Instant acknowledgedAt, Instant resolvedAt,
                       Instant createdAt, boolean pastSla) {
    }

    @Schema(name = "Com058ComplaintPage")
    public record Page(List<Item> items, String nextCursor) {
    }

    @Schema(name = "Com058ComplaintStep")
    public record Step(String kind, String actorType, String actorName, String note, Instant at) {
    }

    @Schema(name = "Com058ComplaintDetail")
    public record Detail(Item item, String description, List<Step> timeline) {
    }
}

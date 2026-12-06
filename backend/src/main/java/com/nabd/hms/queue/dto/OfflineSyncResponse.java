package com.nabd.hms.queue.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.UUID;

/** outcome: applied | duplicate | rejected. realToken is the real token number of a checked-in entry (also for a duplicate: the first check-in's). */
public record OfflineSyncResponse(List<Result> results) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Result(String opId, String outcome, Integer realToken, String error, UUID queueEntryId, UUID patientId) {
    }
}

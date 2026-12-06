package com.nabd.hms.queue.dto;

import jakarta.validation.constraints.NotBlank;

/** expectedStatus is the status the caller's screen shows; required on the API (compare-and-set); null only for server-internal callers that just read the row. */
public record QueueStatusUpdateRequest(@NotBlank String status, @NotBlank String expectedStatus) {
    public QueueStatusUpdateRequest(String status) {
        this(status, null);
    }
}

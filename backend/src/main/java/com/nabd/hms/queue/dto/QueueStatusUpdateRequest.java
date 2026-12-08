package com.nabd.hms.queue.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/** expectedStatus is the status the caller's screen shows (compare-and-set, 409 when stale). Optional on the API; when absent the move is not checked. */
public record QueueStatusUpdateRequest(@NotBlank String status, @Pattern(regexp = ".*\\S.*", message = "must not be blank") String expectedStatus) {
    public QueueStatusUpdateRequest(String status) {
        this(status, null);
    }
}

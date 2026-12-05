package com.nabd.hms.queue.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** ACC-034: a desk device's operation log. opId is made on the device; payload ids and provisional tokens only (no free text beyond the walk-in's name). */
public record OfflineSyncRequest(@NotBlank @Size(max = 64) String deviceId,
                                 @NotEmpty @Size(max = 200) List<@Valid Op> ops) {
    public record Op(@NotBlank @Size(max = 64) String opId,
                     @NotNull @Pattern(regexp = "check_in|status|register") String type,
                     @NotNull Map<String, Object> payload,
                     Instant clientTime) {
    }
}

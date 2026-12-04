package com.nabd.hms.auth.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PLT-012: staff whose emergency access an owner removed (and can restore). */
public record BreakGlassRemovedResponse(List<Item> items) {
    public record Item(UUID staffId, String staffName, Instant removedAt) {
    }
}

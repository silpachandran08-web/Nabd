package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PHL-015: prescriptions with a balance still to dispense (a short fill, or refills left). */
public final class OpenBalanceDtos {

    private OpenBalanceDtos() {
    }

    /** nextFillFrom: when a new refill may start (last fill + refill interval), null when the prescription sets none; notifiedAt: the last "ready for pickup" message. */
    @Schema(name = "PharmacyOpenBalance")
    public record Item(WorklistDtos.Entry entry, Instant lastFillAt, Instant nextFillFrom, Instant notifiedAt) {
    }

    @Schema(name = "PharmacyOpenBalancePage")
    public record Page(List<Item> items, String nextCursor) {
    }

    @Schema(name = "PharmacyOpenBalanceNotifyRequest")
    public record NotifyRequest(@NotEmpty @Size(max = 50) List<UUID> worklistEntryIds) {
    }

    /** accepted: messages asked for; skipped: not open, already told since the last fill, no template, or the patient opted out. */
    @Schema(name = "PharmacyOpenBalanceNotifyResult")
    public record NotifyResult(int accepted, int skipped) {
    }
}

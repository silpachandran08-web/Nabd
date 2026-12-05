package com.nabd.hms.clinical.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** CLN-025 prescription routing shapes. */
public final class RxRoutingDtos {

    private RxRoutingDtos() {
    }

    /** choice: clinic_pharmacy | patient_choice. reason: why the patient chose elsewhere (optional, kept in the audit row only). */
    @Schema(name = "RxRoutingRequest")
    public record Request(@NotBlank @Size(max = 30) String choice, @Size(max = 500) String reason) {
    }

    /** here: item ids filled at the clinic pharmacy; outside: item ids the patient buys elsewhere. */
    @Schema(name = "RxRoutingSections")
    public record Sections(List<UUID> here, List<UUID> outside) {
    }

    /** CLN-025 / PHL-034: a pharmacy of another clinic dispensed this Rx through the exchange (display name and time only). */
    @Schema(name = "RxNetworkDispense")
    public record NetworkDispense(String pharmacy, Instant at) {
    }

    /** choice is null until one is recorded (the sections then show the sign-time split). */
    @Schema(name = "RxRouting")
    public record Response(String choice, Sections sections, List<NetworkDispense> networkDispensed) {
    }
}

package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.UUID;

/** PHL-033: the directory of local prescribers, built from paper prescriptions and editable. */
public final class PrescriberDtos {

    private PrescriberDtos() {
    }

    @Schema(name = "OutsidePrescriber")
    public record Entry(UUID id, String name, String regNo, String council, String clinicName, String phone, int seenCount, Instant lastSeenAt) {
    }

    /** Every field is optional; a field left out keeps its value, a blank council/clinic/phone clears it. The registration number is not editable. */
    @Schema(name = "OutsidePrescriberPatchRequest")
    public record PatchRequest(@Size(min = 1, max = 120) @jakarta.validation.constraints.Pattern(regexp = ".*\\S.*") String name,
                               @Size(max = 120) String council, @Size(max = 120) String clinicName, @Size(max = 20) String phone) {
    }
}

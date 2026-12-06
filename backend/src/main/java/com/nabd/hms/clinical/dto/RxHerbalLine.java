package com.nabd.hms.clinical.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/** CLN-057 (AYU-03): the herbal part of an ayurvedic line. formulationId is a formulation of the clinic's own list
 * (GET /v1/specialty/ayu/formulations); anupana (the vehicle) and timing are separate fields from the dose. */
@Schema(name = "RxHerbalLine")
public record RxHerbalLine(UUID formulationId, @Size(max = 80) String dose, @Size(max = 80) String anupana,
                           @Size(max = 80) String timing, @Size(max = 80) String duration) {
}

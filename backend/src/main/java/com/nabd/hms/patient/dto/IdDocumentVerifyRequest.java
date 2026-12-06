package com.nabd.hms.patient.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** ACC-036: POST /v1/patients/id-documents/verify. `cardData` is what the desk bridge read, with its signature. */
@Schema(name = "IdDocumentVerifyRequest")
public record IdDocumentVerifyRequest(
        @NotBlank @Pattern(regexp = "emirates_id") String type,
        @NotBlank @Size(max = 32) String number,
        @Valid CardData cardData
) {
    @Schema(name = "IdDocumentCardData")
    public record CardData(@NotBlank @Size(max = 4000) String payload, @NotBlank @Size(max = 200) String signature) {
    }
}

package com.nabd.hms.patient.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/** ACC-036: the number is valid. `normalised` is the 15 digits; `duplicateOf` is another patient of this clinic with the same ID. */
@Schema(name = "IdDocumentVerifyResponse")
public record IdDocumentVerifyResponse(boolean valid, String normalised, UUID duplicateOf) {
}

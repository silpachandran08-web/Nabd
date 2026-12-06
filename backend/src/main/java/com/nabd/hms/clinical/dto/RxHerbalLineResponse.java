package com.nabd.hms.clinical.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/** CLN-057: a stored herbal line. formulationName is the name when the line was saved (a later rename does not change it). */
@Schema(name = "RxHerbalLineResponse")
public record RxHerbalLineResponse(UUID formulationId, String formulationName, String dose, String anupana, String timing, String duration) {
}

package com.nabd.hms.exchange.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** PHL-034 network Rx claim shapes. No patient field anywhere: a claim names the Rx, the issuer, the lines and the quantities. */
public final class RxClaimDtos {

    private RxClaimDtos() {
    }

    @Schema(name = "RxClaimLine")
    public record ClaimLine(@NotBlank @Size(max = 64) String lineRef, @NotNull @DecimalMin(value = "0", inclusive = false) BigDecimal qty) {
    }

    /** signature: the scanned Rx QR text (it carries the issuer's ES256 signature over the Rx id and tenant). */
    @Schema(name = "RxClaimRequest")
    public record ClaimRequest(@NotNull UUID rxId, @NotNull UUID issuerTenantRef, @NotEmpty @Size(max = 50) List<@Valid ClaimLine> lines,
                               @NotBlank @Size(max = 1000) String signature) {
    }

    @Schema(name = "RxClaimRemaining")
    public record Remaining(String lineRef, BigDecimal remaining) {
    }

    @Schema(name = "RxClaimCreated")
    public record Created(List<Remaining> remaining) {
    }

    @Schema(name = "RxClaimStatus")
    public record Status(List<Remaining> lines) {
    }
}

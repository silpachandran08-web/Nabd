package com.nabd.hms.billing.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** FIN-030: a priced treatment plan the patient approves on WhatsApp. Money is in the currency's minor unit. */
public final class EstimateDtos {

    private EstimateDtos() {
    }

    public record LineRequest(@NotBlank String chargeCode, @Min(1) @Max(999) int quantity) {
    }

    /** validDays defaults to 30. */
    public record CreateRequest(@NotNull UUID patientId, UUID visitId, @NotEmpty @Size(max = 50) @Valid List<LineRequest> lines,
                                @Min(1) @Max(365) Integer validDays) {
    }

    /** Edit = the full new line list; the old version stays as it was and is marked superseded. */
    public record NewVersionRequest(@NotEmpty @Size(max = 50) @Valid List<LineRequest> lines, @Min(1) @Max(365) Integer validDays) {
    }

    public record Tax(String type, BigDecimal rate, long amountMinor) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "EstimateItem")
    public record Item(UUID id, int position, String chargeCode, String description, int quantity, long netMinor, List<Tax> taxes,
                       long taxMinor, long totalMinor, boolean approved, UUID bookingRequestId, UUID invoiceLineId) {
    }

    public record Estimate(UUID id, String number, int version, UUID patientId, UUID visitId, String status, String currency,
                           long subtotalMinor, long taxMinor, long totalMinor, LocalDate validUntil, boolean expired,
                           Instant sentAt, Instant approvedAt, List<Item> items) {
    }

    public record SendResponse(UUID secureLinkId) {
    }

    /** What the Edge sends: the patient's phone hash and the item numbers (positions) they approve; empty or absent = all items. */
    @io.swagger.v3.oas.annotations.media.Schema(name = "EstimateApproveRequest")
    public record ApproveRequest(@NotBlank @jakarta.validation.constraints.Pattern(regexp = "[0-9a-f]{64}") String phoneHash,
                                 @Size(max = 50) List<Integer> positions) {
    }

    public record ApproveResponse(Instant approvedAt, List<UUID> bookingRequestIds) {
    }

    /** One approved, not yet billed item the cashier can add at the estimate price ("From estimate EST-0012"). */
    public record CheckoutItem(UUID estimateItemId, String estimateNumber, String chargeCode, String description, int quantity,
                               long unitPriceMinor, String currency) {
    }
}

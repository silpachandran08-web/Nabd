package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** PHL-027: a delivery received against a purchase order. The supplier is the PO's; each line fills one PO line. */
public final class PoReceiptDtos {

    private PoReceiptDtos() {
    }

    /**
     * qty is the paid quantity delivered (damagedQty of it arrived damaged and goes to quarantine); freeQty is the free scheme quantity.
     * A line the delivery is short on simply carries the smaller qty; a PO line left out received nothing.
     */
    @Schema(name = "PharmacyPoReceiptLineRequest")
    public record LineRequest(
            @NotNull UUID poLineId,
            @NotBlank @Size(max = 60) String batchNo,
            @NotNull LocalDate expiryDate,
            @NotNull @PositiveOrZero @Digits(integer = 10, fraction = 2) BigDecimal mrp,
            @NotNull @PositiveOrZero @Digits(integer = 6, fraction = 2) BigDecimal rate, // rate x qty (max 1e6) must fit line_total numeric(14,2)
            @Positive @Max(1_000_000) int qty,
            @PositiveOrZero @Max(1_000_000) Integer freeQty,
            @PositiveOrZero @Max(1_000_000) Integer damagedQty,
            @PositiveOrZero @Digits(integer = 3, fraction = 2) BigDecimal taxRate) {
        public int freeQtyOrZero() {
            return freeQty == null ? 0 : freeQty;
        }

        public int damagedQtyOrZero() {
            return damagedQty == null ? 0 : damagedQty;
        }

        public BigDecimal taxRateOrZero() {
            return taxRate == null ? BigDecimal.ZERO : taxRate;
        }
    }

    @Schema(name = "PharmacyPoReceiptRequest")
    public record Request(
            @NotBlank @Size(max = 60) String billNumber,
            @NotNull LocalDate billDate,
            @NotEmpty @Size(max = 200) List<@Valid @NotNull LineRequest> lines,
            UUID witnessStaffId, @Size(max = 20) String witnessPin) {
    }

    /** rateVariance = received rate - PO rate (negative when cheaper); rateVariancePct is null when the PO rate is 0; rateWarning when the rate is above the PO rate. */
    @Schema(name = "PharmacyPoReceiptLine")
    public record Line(UUID poLineId, UUID itemId, UUID batchId, UUID damagedBatchId, int acceptedQty, int damagedQty, BigDecimal rateVariance,
                       BigDecimal rateVariancePct, boolean rateWarning) {
    }

    /** balancesWaiting: patients with an open balance of the received items (PHL-015). */
    @Schema(name = "PharmacyPoReceiptResponse")
    public record Response(UUID receiptId, String poStatus, BigDecimal subtotal, int balancesWaiting, List<Line> lines) {
    }
}

package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PHL-036: the queue of bills a counter device made offline, uploaded in one batch. */
public final class OfflineBillDtos {

    private OfflineBillDtos() {
    }

    /** @param unitPrice PHL-037: the price the device showed (null = not sent); a difference from the price list is reported as a conflict, the bill is priced by the server;
     *  @param batchId PHL-037: the batch the counter picked on the device (null = not sent); an expired one is reported as a conflict */
    @Schema(name = "OfflineBillLine")
    public record Line(@NotBlank @Size(max = 60) String chargeCode, @Min(1) int quantity, UUID prescriptionItemId, @Size(max = 200) String scheduleAckReason,
                       @DecimalMin("0") @Digits(integer = 10, fraction = 2) BigDecimal unitPrice, UUID batchId) {
    }

    @Schema(name = "OfflineBillPayment")
    public record Payment(@NotNull @Pattern(regexp = "cash|card|upi|other|upi_unverified") String method,
                          @NotNull @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) BigDecimal amount, @Size(max = 100) String reference) {
    }

    /** @param clientId made on the device (UUID v7): the exactly-once key; @param provisionalNo PH-OFF-&lt;deviceId&gt;-&lt;seq&gt;;
     *  @param createdAt when the sale happened on the device */
    @Schema(name = "OfflineBill")
    public record Bill(@NotNull UUID clientId, @NotBlank @Pattern(regexp = "PH-OFF-[A-Za-z0-9]{1,20}-[0-9]{1,10}") String provisionalNo, @NotNull Instant createdAt,
                       @NotEmpty @Size(max = 100) @Valid List<Line> lines, @Size(max = 4) @Valid List<Payment> payments) {
    }

    @Schema(name = "OfflineBillSyncRequest")
    public record Request(@NotBlank @Pattern(regexp = "[A-Za-z0-9]{1,20}") String deviceId, @NotEmpty @Valid List<Bill> bills) {
    }

    /** @param status created (first sync), duplicate (already synced: the original invoice) or conflict (not billed, stays queued; {@code error} says why) */
    @Schema(name = "OfflineBillResult")
    public record Result(UUID clientId, String status, String invoiceNumber, UUID invoiceId, String error) {
    }

    @Schema(name = "OfflineBillSyncResponse")
    public record Response(List<Result> results) {
    }
}

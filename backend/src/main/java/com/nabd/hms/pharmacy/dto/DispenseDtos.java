package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** PHL-014: one-action dispense of an e-Rx into a bill. */
public final class DispenseDtos {

    private DispenseDtos() {
    }

    /** A line is either dispensed ({@code itemId} + {@code qty}) or marked not dispensed with a reason. */
    @Schema(name = "PharmacyDispenseLineRequest")
    public record LineRequest(@NotNull UUID prescriptionItemId, UUID itemId, @Min(1) Integer qty,
                              @Size(max = 200) String notDispensedReason, @Size(max = 200) String scheduleAckReason) {
    }

    @Schema(name = "PharmacyDispensePaymentRequest")
    public record PaymentRequest(@NotNull @Pattern(regexp = "cash|card|upi|other") String method,
                                 @NotNull @DecimalMin("0.01") BigDecimal amount, @Size(max = 100) String reference) {
    }

    /** Give the worklist entry or the prescription (one of them). */
    @Schema(name = "PharmacyDispenseRequest")
    public record Request(UUID worklistEntryId, UUID prescriptionId, @NotEmpty @Valid List<LineRequest> lines,
                          @Valid @Size(max = 4) List<PaymentRequest> payments) {
    }

    @Schema(name = "PharmacyDispenseCreated")
    public record Created(UUID dispenseId, UUID invoiceId, String invoiceNumber, String status) {
    }

    @Schema(name = "PharmacyDispenseBatch")
    public record Batch(UUID batchId, String batchNo, LocalDate expiryDate, int qty) {
    }

    /** itemId null = no price-list item matched the drug: the pharmacist must choose one ("choose item") or mark the line not dispensed.
     *  proposedQty null = nothing left to dispense on this line. */
    @Schema(name = "PharmacyDispenseProposalLine")
    public record ProposalLine(UUID prescriptionItemId, String drugName, String sig, UUID itemId, String itemName, String chargeCode,
                               BigDecimal prescribedQty, BigDecimal remainingQty, Integer proposedQty, Integer packSize, BigDecimal unitPrice,
                               BigDecimal taxRatePercent, boolean inStock, List<Batch> batches) {
    }

    @Schema(name = "PharmacyDispenseProposal")
    public record Proposal(UUID worklistEntryId, UUID prescriptionId, String patientName, String status, List<ProposalLine> lines) {
    }

    @Schema(name = "PharmacyDispenseViewLine")
    public record ViewLine(UUID itemId, String itemName, UUID batchId, String batchNo, int qty, String scheduleClass) {
    }

    @Schema(name = "PharmacyDispense")
    public record View(UUID id, UUID invoiceId, String status, String source, UUID prescriptionId, UUID worklistEntryId, UUID patientId,
                       String prescriberName, UUID prescriberId, UUID dispensedBy, UUID verifiedBy, Instant dispensedAt, List<ViewLine> lines) {
    }

    @Schema(name = "PharmacyDispensePage")
    public record Page(List<View> items, String nextCursor) {
    }
}

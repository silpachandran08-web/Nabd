package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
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

    /** PHL-006: a batch the pharmacist chose instead of the first-expiry one. */
    @Schema(name = "PharmacyDispenseBatchPick")
    public record BatchPickRequest(@NotNull UUID batchId, @Min(1) int qty) {
    }

    /** A line is either dispensed ({@code itemId} + {@code qty}) or marked not dispensed with a reason. {@code batchPicks} (quantities adding
     *  up to {@code qty}) overrides the FEFO choice and needs {@code fefoOverrideReason}. */
    @Schema(name = "PharmacyDispenseLineRequest")
    public record LineRequest(@NotNull UUID prescriptionItemId, UUID itemId, @Min(1) Integer qty,
                              @Size(max = 200) String notDispensedReason, @Size(max = 200) String scheduleAckReason,
                              @Valid @Size(max = 10) List<BatchPickRequest> batchPicks, @Size(max = 200) String fefoOverrideReason,
                              @Valid Substitution substitution) {
    }

    /** PHL-016: the chosen item is not the prescribed product: the patient agreed (ticked by the pharmacist) and why. Present only for a substitution. */
    @Schema(name = "PharmacyDispenseSubstitution")
    public record Substitution(@NotNull Boolean consent, @NotBlank @Size(max = 200) String reason) {
    }

    /** PHL-016: a stocked item with the same ingredients, strength and form as the prescribed product. */
    @Schema(name = "PharmacyEquivalent")
    public record Equivalent(UUID itemId, String chargeCode, String name, int onHand, BigDecimal price) {
    }

    @Schema(name = "PharmacyDispensePaymentRequest")
    public record PaymentRequest(@NotNull @Pattern(regexp = "cash|card|upi|other") String method,
                                 @NotNull @DecimalMin("0.01") BigDecimal amount, @Size(max = 100) String reference) {
    }

    /** Give the worklist entry or the prescription (one of them). */
    @Schema(name = "PharmacyDispenseRequest")
    public record Request(UUID worklistEntryId, UUID prescriptionId, @NotEmpty @Valid List<LineRequest> lines,
                          @Valid @Size(max = 4) List<PaymentRequest> payments,
                          /** PHL-024: the second signer for an NDPS / SFDA / MOHAP / MOPH controlled item (another staff member with pharmacy:adjust_approve) and their PIN. */
                          UUID witnessStaffId, @Size(max = 32) String witnessPin) {
    }

    /** PHL-014 one-action: bill the whole pre-filled proposal (exact prescribed quantity, FEFO batches, catalogue price). Give the entry or the prescription. */
    @Schema(name = "PharmacyDispenseFromRxRequest")
    public record FromRxRequest(UUID worklistEntryId, UUID prescriptionId, UUID witnessStaffId, @Size(max = 32) String witnessPin,
                              @Size(max = 200) String scheduleAckReason) {
    }

    /** replayed = this entry was already billed (a repeat click); skippedPrescriptionItemIds = lines needing a pharmacist's choice (no item, no usable stock, nothing left), left open. */
    @Schema(name = "PharmacyDispenseFromRxResult")
    public record FromRxResult(UUID dispenseId, UUID invoiceId, String invoiceNumber, String status, boolean replayed, List<UUID> skippedPrescriptionItemIds) {
    }

    @Schema(name = "PharmacyDispenseCreated")
    public record Created(UUID dispenseId, UUID invoiceId, String invoiceNumber, String status) {
    }

    @Schema(name = "PharmacyDispenseBatch")
    /** @param warning {@code expires-mid-course} when the batch runs out before the course does */
    public record Batch(UUID batchId, String batchNo, LocalDate expiryDate, int qty, String warning) {
    }

    /** itemId null = no price-list item matched the drug: the pharmacist must choose one ("choose item") or mark the line not dispensed.
     *  proposedQty null = nothing left to dispense on this line. */
    @Schema(name = "PharmacyDispenseProposalLine")
    public record ProposalLine(UUID prescriptionItemId, String drugName, String sig, UUID itemId, String itemName, String chargeCode,
                               BigDecimal prescribedQty, BigDecimal remainingQty, Integer proposedQty, Integer packSize, BigDecimal unitPrice,
                               BigDecimal taxRatePercent, boolean inStock, List<Batch> batches,
                               boolean noSubstitution, List<Equivalent> substitutes) {
    }

    @Schema(name = "PharmacyDispenseProposal")
    public record Proposal(UUID worklistEntryId, UUID prescriptionId, String patientName, String status, List<ProposalLine> lines) {
    }

    @Schema(name = "PharmacyDispenseViewLine")
    public record ViewLine(UUID itemId, String itemName, UUID batchId, String batchNo, int qty, String scheduleClass,
                           UUID substitutedFromItemId, String substitutionReason, Boolean substitutionConsent) {
    }

    @Schema(name = "PharmacyDispense")
    public record View(UUID id, UUID invoiceId, String status, String source, UUID prescriptionId, UUID worklistEntryId, UUID patientId,
                       String prescriberName, UUID prescriberId, UUID dispensedBy, UUID verifiedBy, Instant verifiedAt, Instant dispensedAt, List<ViewLine> lines) {
    }

    @Schema(name = "PharmacyDispensePage")
    public record Page(List<View> items, String nextCursor) {
    }
}

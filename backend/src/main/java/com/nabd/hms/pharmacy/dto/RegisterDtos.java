package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** PHL-022: the statutory controlled-drug registers. */
public final class RegisterDtos {

    private RegisterDtos() {
    }

    /** One register row; occurredAt is the sale time of a bill made offline (null otherwise) and recordedLate marks a row written at sync time (PHL-038); PHL-024: witnessStaffId is the second signer, qtyDelta the signed stock effect (running balance = previous + qtyDelta) and movementReason the why (loss report reference included); patientName and patientAddress are decrypted for this read. A correction row carries correctsEntryId and the field it changed. */
    @Schema(name = "PharmacyRegisterEntry")
    public record Entry(UUID id, long seq, String registerType, String entryKind, UUID itemId, String itemName, UUID batchId, String batchNo,
                        int qty, Integer runningBalance, String patientName, String patientAddress, String prescriberName,
                        String prescriberRegNo, String rxRef, UUID recordedBy, Instant recordedAt, LocalDate entryDate,
                        UUID correctsEntryId, Long correctsSeq, String correctionField, String correctionReason, LocalDate retainUntil,
                        Instant occurredAt, boolean recordedLate, UUID witnessStaffId, Integer qtyDelta, String movementReason) {
    }

    @Schema(name = "PharmacyRegisterPage")
    public record Page(List<Entry> entries, String nextCursor) {
    }

    /** PHL-024: one batch of a register: its running balance in the register against the stock on hand. flagId is set while a reconciliation mismatch is open. */
    @Schema(name = "PharmacyRegisterBalance")
    public record Balance(UUID itemId, String itemName, UUID batchId, String batchNo, int registerBalance, int onHand, boolean matches, UUID flagId) {
    }

    /** PHL-024: the recomputed hash chain of a register; brokenAtSeq is the first row whose stored hash does not match its content. */
    @Schema(name = "PharmacyRegisterChainCheck")
    public record ChainCheck(boolean intact, long rows, Long brokenAtSeq) {
    }

    /** PHL-024: closing a mismatch flag; allowed only once the register balance equals the on-hand again (fix it with a witnessed adjustment first). */
    @Schema(name = "PharmacyRegisterFlagResolution")
    public record FlagResolution(@NotBlank @Size(max = 500) String note) {
    }

    /** field: patient_name, patient_address, prescriber_name, prescriber_reg_no, rx_ref or qty. */
    @Schema(name = "PharmacyRegisterCorrectionRequest")
    public record CorrectionRequest(UUID correctsEntryId, @NotBlank @Size(max = 30) String field, @NotBlank @Size(max = 500) String newValue,
                                    @NotBlank @Size(max = 500) String reason, UUID witnessStaffId, @Size(max = 20) String witnessPin) {
    }

    /** What the inspector export sends back: the file and its name. */
    public record Export(String filename, String contentType, byte[] body) {
    }
}

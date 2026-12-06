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

    /** One register row; occurredAt is the sale time of a bill made offline (null otherwise) and recordedLate marks a row written at sync time (PHL-038); patientName and patientAddress are decrypted for this read. A correction row carries correctsEntryId and the field it changed. */
    @Schema(name = "PharmacyRegisterEntry")
    public record Entry(UUID id, long seq, String registerType, String entryKind, UUID itemId, String itemName, UUID batchId, String batchNo,
                        int qty, Integer runningBalance, String patientName, String patientAddress, String prescriberName,
                        String prescriberRegNo, String rxRef, UUID recordedBy, Instant recordedAt, LocalDate entryDate,
                        UUID correctsEntryId, Long correctsSeq, String correctionField, String correctionReason, LocalDate retainUntil,
                        Instant occurredAt, boolean recordedLate) {
    }

    @Schema(name = "PharmacyRegisterPage")
    public record Page(List<Entry> entries, String nextCursor) {
    }

    /** field: patient_name, patient_address, prescriber_name, prescriber_reg_no, rx_ref or qty. */
    @Schema(name = "PharmacyRegisterCorrectionRequest")
    public record CorrectionRequest(UUID correctsEntryId, @NotBlank @Size(max = 30) String field, @NotBlank @Size(max = 500) String newValue,
                                    @NotBlank @Size(max = 500) String reason) {
    }

    /** What the inspector export sends back: the file and its name. */
    public record Export(String filename, String contentType, byte[] body) {
    }
}

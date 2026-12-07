package com.nabd.hms.nursing.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.util.UUID;

/** NUR-B2: what the nurse typed. CLN-052: scheduleDoseCode optionally links it to the child's calendar dose. */
public record VaccineRecordRequest(
        @NotNull UUID patientId,
        UUID queueEntryId,
        @NotBlank @Size(max = 200) String vaccineName,
        @NotBlank @Size(max = 100) String dose,
        @NotNull @Pattern(regexp = "IM|IV|SC|infusion|oral|topical") String route,
        @Size(max = 100) String site,
        @Size(max = 100) String lotNumber,
        LocalDate expiryDate,
        @Size(max = 1000) String notes,
        @Pattern(regexp = "^[A-Za-z0-9_.-]{1,40}$") @io.swagger.v3.oas.annotations.media.Schema(description = "CLN-052: the child's schedule dose this record gives; 409 DOSE_ALREADY_GIVEN if it is already given") String scheduleDoseCode
) {
}

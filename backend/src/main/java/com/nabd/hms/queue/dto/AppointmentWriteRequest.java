package com.nabd.hms.queue.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.UUID;

/** ACC-014: slotType is the visit type asked first (sick/well/...); slotTypeOverrideReason lets the desk book against a session typed differently. IDC-011: actedByPatientId / actedByRelation (both or neither) record who booked on the patient's behalf; the desk sets them when "on behalf of" is ticked. */
public record AppointmentWriteRequest(@NotNull UUID patientId, @NotNull UUID doctorId, @NotNull Instant startTime,
                                       Boolean isFollowUp, UUID actedByPatientId, @Pattern(regexp = "^[a-z_]{2,20}$") String actedByRelation,
                                       @Pattern(regexp = "^[a-z0-9_]{1,30}$") String slotType, @Size(max = 300) String slotTypeOverrideReason) {
    public AppointmentWriteRequest(UUID patientId, UUID doctorId, Instant startTime, Boolean isFollowUp) {
        this(patientId, doctorId, startTime, isFollowUp, null, null, null, null);
    }

    public AppointmentWriteRequest(UUID patientId, UUID doctorId, Instant startTime, Boolean isFollowUp, UUID actedByPatientId, String actedByRelation) {
        this(patientId, doctorId, startTime, isFollowUp, actedByPatientId, actedByRelation, null, null);
    }

    public boolean isFollowUpOrDefault() {
        return Boolean.TRUE.equals(isFollowUp);
    }
}

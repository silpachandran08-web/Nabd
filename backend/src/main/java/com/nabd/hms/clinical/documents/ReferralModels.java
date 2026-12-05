package com.nabd.hms.clinical.documents;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.UUID;

/** CLN-013: wire shapes for a doctor's referral to another department. */
public final class ReferralModels {
    private ReferralModels() {
    }

    /** urgency defaults to routine when omitted. */
    public record ReferralRequest(@NotNull UUID toDepartmentId, UUID toDoctorId,
                                  @NotNull @Pattern(regexp = "today|later") String when,
                                  @NotBlank @Size(max = 4000) String reason,
                                  @Pattern(regexp = "routine|urgent") String urgency) {
    }

    /** newQueueEntryId / tokenNumber / doctorId are set for 'today'; bookingRequestId is always null (see V4550). */
    public record ReferralResponse(UUID referralId, UUID documentId, UUID newQueueEntryId, UUID bookingRequestId,
                                   Integer tokenNumber, UUID doctorId) {
    }

    /** The receiving doctor's view of the referral that brought this visit: reason and the issued letter. */
    public record ReferralIn(UUID referralId, UUID fromQueueEntryId, String reason, String urgency, ClinicalDocumentModels.DocumentResponse document) {
    }

    /** One 'later' referral waiting for the desk to book. No clinical text. */
    public record PendingReferral(UUID referralId, UUID patientId, String patientName, UUID toDepartmentId, String toDepartmentName,
                                  UUID toDoctorId, String urgency, Instant createdAt) {
    }
}

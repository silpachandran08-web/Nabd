package com.nabd.hms.identity.api;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * IDC-037: the platform operator's review of council registrations (a document the doctor uploaded). The operator console (platform
 * module) owns the permission and the audit row; identity owns the registration. Not tenant bound: it runs for an operator.
 */
public interface RegistrationReview {

    /** One pending registration with its document reference. The number is shown in full: the operator compares it with the document. */
    @Schema(name = "PractitionerReviewItem")
    record Item(UUID registrationId, String region, String registry, String number, String specialty, LocalDate validFrom, LocalDate validUntil, UUID documentRef,
                Instant createdAt) {
    }

    /** @param changed false when the registration was already verified (a repeat); then no event and no audit row are written */
    @Schema(name = "PractitionerReviewDecision")
    record Decision(UUID registrationId, String method, Instant verifiedAt, UUID tenantId, String registry, boolean changed) {
    }

    List<Item> queue();

    /** Verifies by DOCUMENT_REVIEW. 404 unknown, 409 document-missing or registration-rejected. Idempotent. */
    Decision verify(UUID operatorId, UUID registrationId, String note);
}

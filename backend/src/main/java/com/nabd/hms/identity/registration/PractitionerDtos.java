package com.nabd.hms.identity.registration;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** IDC-037: request and response bodies of the practitioner registration endpoints. */
public final class PractitionerDtos {

    private PractitionerDtos() {
    }

    @Schema(name = "PractitionerLinkRequest")
    public record LinkRequest(@NotNull UUID staffId) {
    }

    @Schema(name = "PractitionerLinked")
    public record Linked(UUID staffId, UUID practitionerId) {
    }

    @Schema(name = "PractitionerRegistrationRequest")
    public record AddRequest(
            @NotBlank @Pattern(regexp = "NMC|STATE_MC|HPR|DHA|DOH_AD|MOHAP|SCFHS|QCHP") String registry,
            @NotBlank @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9@._/ -]{0,59}$") String number,
            @Size(min = 1, max = 80) String specialty,
            LocalDate validFrom,
            LocalDate validUntil,
            UUID documentRef) {
    }

    @Schema(name = "PractitionerRegistrationAdded")
    public record Added(UUID registrationId, UUID practitionerId, String status) {
    }

    @Schema(name = "PractitionerRegistrationVerifyRequest")
    public record VerifyRequest(@NotBlank @Pattern(regexp = "REGISTRY_API|DOCUMENT_REVIEW") String method, @Size(max = 200) String note) {
    }

    @Schema(name = "PractitionerRegistrationVerified")
    public record Verified(UUID registrationId, String method, Instant verifiedAt) {
    }

    /** @param state verified | expired | pending | rejected; {@code expired} wins over verified once valid_until has passed on the clinic's date */
    @Schema(name = "PractitionerRegistrationView")
    public record RegistrationView(UUID id, String registry, String numberHint, String specialty, LocalDate validFrom, LocalDate validUntil, String state,
                                   String verificationMethod, Instant verifiedAt) {
    }

    @Schema(name = "StaffPractitionerRegistrations")
    public record StaffRegistrations(UUID staffId, UUID practitionerId, List<RegistrationView> registrations) {
    }

    @Schema(name = "PractitionerBackfillResult")
    public record BackfillResult(boolean dryRun, int staffScanned, int practitioners, int registrations, int skipped) {
    }
}

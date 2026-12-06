package com.nabd.hms.identity.link;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.RequestMeta;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * IDC-033: the desk links a patient of this clinic to their Nabd identity. The clinic comes from the token (the body's tenantId must
 * match it, never select another clinic); a wrong, expired, used or foreign code is one generic 401.
 */
@RestController
class PersonLinkController {

    @Schema(name = "PersonLinkOtpRequest")
    record OtpRequest(@NotNull UUID patientId) {
    }

    @Schema(name = "PersonLinkOtpResponse")
    record OtpResponse(String otpChallengeId, Instant expiresAt) {
    }

    @Schema(name = "PersonLinkRequest")
    record LinkRequest(@NotNull UUID tenantId, @NotNull UUID patientId, @NotBlank @Pattern(regexp = "^[A-Za-z0-9_-]{16,64}$") String otpChallengeId,
                       @NotBlank @Pattern(regexp = "^\\d{6}$") String otp, UUID confirmPersonId, @NotNull Boolean consent) {
        /** The code must not appear in any log line built from this object. */
        @Override
        public String toString() {
            return "PersonLinkRequest[patientId=" + patientId + "]";
        }
    }

    @Schema(name = "PersonLinkCandidate")
    record CandidateDto(UUID personId, String firstName, List<String> facilities) {
    }

    @Schema(name = "PersonLinkResponse")
    record LinkResponse(String personRef, String assurance) {
    }

    @Schema(name = "PersonVerifyRequest")
    record VerifyRequest(@NotBlank @Pattern(regexp = "abha") String method, @NotBlank @Pattern(regexp = "^[A-Za-z0-9_.:-]{4,100}$") @Size(max = 100) String abhaTxnRef) {
    }

    @Schema(name = "PersonVerifyResponse")
    record VerifyResponse(String assurance) {
    }

    @Schema(name = "PersonLinkStatus")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    record StatusResponse(boolean linked, String assurance, List<String> verifiedIds) {
    }

    private final PersonLinkService service;
    private final LinkOtpDelivery delivery;

    PersonLinkController(PersonLinkService service, LinkOtpDelivery delivery) {
        this.service = service;
        this.delivery = delivery;
    }

    /** Sends the code to the patient's registered number (committed first, sent after). */
    @PostMapping("/v1/identity/persons/link/otp")
    @PreAuthorize("hasAuthority('patients:edit')")
    OtpResponse otp(@Valid @RequestBody OtpRequest req) {
        PersonLinkService.Otp otp = service.requestOtp(req.patientId());
        delivery.send(otp);
        return new OtpResponse(otp.challengeId(), otp.expiresAt());
    }

    @PostMapping("/v1/identity/persons/link")
    @PreAuthorize("hasAuthority('patients:edit')")
    LinkResponse link(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody LinkRequest req, HttpServletRequest http) {
        if (!Boolean.TRUE.equals(req.consent())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "consent-required", "Consent needed", "The patient must agree to link their records before they are linked.");
        }
        PersonLinkService.Result r = service.link(req.tenantId(), req.patientId(), req.otpChallengeId(), req.otp(), req.confirmPersonId(), UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
        return switch (r.kind()) {
            case LINKED -> new LinkResponse(r.personRef(), r.assurance());
            case OTP_INVALID -> throw new ApiException(HttpStatus.UNAUTHORIZED, "otp-invalid", "Code not valid", "The code is wrong or expired. Request a new one.");
            case CONFIRM_PERSON -> throw new ApiException(HttpStatus.CONFLICT, "confirm-person", "Confirm the identity",
                    "This mobile number already has an identity with the same date of birth. Ask the patient whether it is them, then confirm it.",
                    java.util.Map.of("candidates", r.candidates().stream().map(c -> new CandidateDto(c.personId(), c.firstName(), c.facilities())).toList()));
        };
    }

    @PostMapping("/v1/identity/persons/{ref}/verify")
    @PreAuthorize("hasAuthority('patients:edit')")
    VerifyResponse verify(@AuthenticationPrincipal Jwt jwt, @PathVariable String ref, @Valid @RequestBody VerifyRequest req, HttpServletRequest http) {
        return new VerifyResponse(service.verifyAbha(ref, req.abhaTxnRef(), UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http)));
    }

    @GetMapping("/v1/identity/persons/{ref}/link-status")
    @PreAuthorize("hasAuthority('patients:view')")
    StatusResponse status(@PathVariable String ref) {
        PersonLinkService.Status s = service.status(ref);
        return new StatusResponse(s.linked(), s.assurance(), s.verifiedIds());
    }
}

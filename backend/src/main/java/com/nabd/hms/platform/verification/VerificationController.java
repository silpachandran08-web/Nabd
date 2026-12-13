package com.nabd.hms.platform.verification;

import com.nabd.hms.common.RequestMeta;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * PLG-LIVE: the owner's registrations (setup:view / setup:edit, built-in Owner role and a single-use step-up, checked in the service)
 * and the operator's decision (onboarding:view / onboarding:edit).
 */
@RestController
class VerificationController {

    @Schema(name = "PlgVerificationRequest")
    record SubmitRequest(@NotBlank @Pattern(regexp = "nmc_reg|state_council_reg|drug_licence|lab_reg|gstin|pan|cea_reg") String kind,
                         @NotBlank @Size(max = 40) String number, @Size(max = 40) String state, UUID staffId,
                         @Size(max = 20) @Pattern(regexp = "[A-Za-z0-9_]*", flags = Pattern.Flag.CASE_INSENSITIVE) String licenceKey) {
    }

    @Schema(name = "PlgVerificationRejectRequest")
    record RejectRequest(@NotBlank @Size(max = 300) String reason) {
    }

    private final VerificationService service;

    VerificationController(VerificationService service) {
        this.service = service;
    }

    @GetMapping("/v1/setup/verification")
    @PreAuthorize("hasAuthority('setup:view')")
    List<VerificationService.View> mine() {
        return service.mine();
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/v1/setup/verification")
    @PreAuthorize("hasAuthority('setup:edit')")
    @ResponseStatus(HttpStatus.CREATED)
    VerificationService.View submit(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody SubmitRequest req, HttpServletRequest http,
                                    @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        return service.submit(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req.kind(), req.number(), req.state(), req.staffId(), req.licenceKey(), stepUpToken);
    }

    @GetMapping("/v1/platform/verifications")
    @PreAuthorize("hasAuthority('onboarding:view')")
    List<VerificationService.QueueItem> queue(@RequestParam(defaultValue = "format_valid") @Pattern(regexp = "format_valid|verified|rejected") String status) {
        return service.queue(status);
    }

    @PostMapping("/v1/platform/verifications/{id}/verify")
    @PreAuthorize("hasAuthority('onboarding:edit')")
    VerificationService.View verify(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt, HttpServletRequest http,
                                    @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        return service.decide(id, true, null, UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), stepUpToken);
    }

    @PostMapping("/v1/platform/verifications/{id}/revoke")
    @PreAuthorize("hasAuthority('onboarding:edit')")
    VerificationService.View revoke(@PathVariable UUID id, @Valid @RequestBody RejectRequest req, @AuthenticationPrincipal Jwt jwt, HttpServletRequest http,
                                    @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        return service.revoke(id, req.reason(), UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), stepUpToken);
    }

    @PostMapping("/v1/platform/verifications/{id}/reject")
    @PreAuthorize("hasAuthority('onboarding:edit')")
    VerificationService.View reject(@PathVariable UUID id, @Valid @RequestBody RejectRequest req, @AuthenticationPrincipal Jwt jwt, HttpServletRequest http,
                                    @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        return service.decide(id, false, req.reason(), UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), stepUpToken);
    }
}

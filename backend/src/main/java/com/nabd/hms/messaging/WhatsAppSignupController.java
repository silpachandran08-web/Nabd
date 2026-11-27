package com.nabd.hms.messaging;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.common.StepUpVerifier;
import com.nabd.hms.organization.export.DataExportService;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * COM-017: the owner connects the clinic's own WhatsApp number. POST needs setup:edit, the built-in Owner role checked on the server,
 * the {@value WhatsAppSignupService#MODULE} entitlement (403 NOT_ENTITLED) and a step-up used once (target "whatsapp-signup"); a retry with the same
 * Idempotency-Key is answered from the first result. GET needs setup:view and also answers the not-entitled owner (the upgrade path).
 * Never logs or returns Meta's code or a token.
 */
@RestController
class WhatsAppSignupController {

    @Schema(name = "WhatsAppEmbeddedSignupRequest")
    record SignupBody(@NotBlank @Size(max = 2048) String code, @NotBlank @Pattern(regexp = "^[0-9]{5,24}$") String phoneNumberId,
                      @NotBlank @Pattern(regexp = "^[0-9]{5,24}$") String wabaId) {
    }

    private final WhatsAppSignupService service;
    private final DataExportService owners;
    private final StepUpVerifier stepUp;

    WhatsAppSignupController(WhatsAppSignupService service, DataExportService owners, StepUpVerifier stepUp) {
        this.service = service;
        this.owners = owners;
        this.stepUp = stepUp;
    }

    @GetMapping("/v1/integrations/whatsapp")
    @PreAuthorize("hasAuthority('setup:view')")
    WhatsAppSignupService.Overview overview(@AuthenticationPrincipal Jwt jwt) {
        return service.overview(tenant(jwt));
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/v1/integrations/whatsapp/embedded-signup")
    @PreAuthorize("hasAuthority('setup:edit')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    WhatsAppSignupService.Started signup(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody SignupBody b, HttpServletRequest http,
                                         @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        UUID staff = UUID.fromString(jwt.getSubject());
        owners.requireOwner(staff);
        service.requireEntitled();
        stepUp.requireFor(stepUpToken, staff, WhatsAppSignupService.STEP_UP_TARGET);
        return service.signup(tenant(jwt), staff, RequestMeta.clientIp(http), b.code(), b.phoneNumberId(), b.wabaId());
    }

    private static UUID tenant(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("tenantId"));
    }
}

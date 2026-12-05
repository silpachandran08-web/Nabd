package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.common.StepUpVerifier;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * PLT-049: what the clinic keeps and for how long (read only: periods are set by the DPO in the database, never through this API) and the
 * legal holds. Placing a hold needs the owner's step-up bound to the scope; releasing needs a reason. No route changes a retention period.
 */
@RestController
class PrivacyRetentionController {

    @Schema(name = "LegalHoldPlace")
    record PlaceBody(@NotBlank String scope, UUID patientId, @NotBlank @Size(max = 500) String reason) {
    }

    @Schema(name = "LegalHoldRelease")
    record ReleaseBody(@NotBlank @Size(max = 500) String reason) {
    }

    private final RetentionService retention;
    private final LegalHoldService holds;
    private final StepUpVerifier stepUp;

    PrivacyRetentionController(RetentionService retention, LegalHoldService holds, StepUpVerifier stepUp) {
        this.retention = retention;
        this.holds = holds;
        this.stepUp = stepUp;
    }

    @GetMapping("/v1/privacy/retention")
    @PreAuthorize("hasAuthority('compliance:view')")
    RetentionService.Overview overview() {
        return retention.overview();
    }

    @GetMapping("/v1/privacy/legal-holds")
    @PreAuthorize("hasAuthority('compliance:view')")
    List<LegalHoldService.Hold> list() {
        return holds.list();
    }

    @Idempotent
    @PostMapping("/v1/privacy/legal-holds")
    @PreAuthorize("hasAuthority('compliance:approve')")
    LegalHoldService.Placed place(@AuthenticationPrincipal Jwt jwt, HttpServletRequest http, @Valid @RequestBody PlaceBody body,
                                  @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        UUID staff = UUID.fromString(jwt.getSubject());
        String target = LegalHoldService.STEP_UP_TARGET + ("tenant".equals(body.scope()) ? "tenant" : String.valueOf(body.patientId())); // the scope names the target, so a mismatched body fails validation (422), not the step-up
        StepUpVerifier.StepUp su = stepUp.requireFor(stepUpToken, staff, target);
        return holds.place(staff, RequestMeta.clientIp(http), body.scope(), body.patientId(), body.reason(), su.assertionId());
    }

    @Idempotent
    @PostMapping("/v1/privacy/legal-holds/{id}/release")
    @PreAuthorize("hasAuthority('compliance:approve')")
    void release(@AuthenticationPrincipal Jwt jwt, HttpServletRequest http, @PathVariable UUID id, @Valid @RequestBody ReleaseBody body) {
        holds.release(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), id, body.reason());
    }
}

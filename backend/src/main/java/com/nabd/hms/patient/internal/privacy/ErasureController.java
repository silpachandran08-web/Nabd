package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.common.StepUpVerifier;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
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

import java.util.UUID;

/**
 * PLT-048: the owner approves an erasure (compliance:approve, step-up naming this request) and may look at what it would do first.
 * Nothing here deletes: approval only schedules the request 48 hours ahead; the worker ({@link ErasureJob}) executes it.
 * The preview is a GET and changes nothing.
 */
@RestController
class ErasureController {

    @Schema(name = "ErasureApprove")
    record ApproveBody(@Size(max = 500) String note) {
    }

    private final ErasureService service;
    private final StepUpVerifier stepUp;

    ErasureController(ErasureService service, StepUpVerifier stepUp) {
        this.service = service;
        this.stepUp = stepUp;
    }

    @Idempotent
    @PostMapping("/v1/privacy/requests/{id}/approve-erasure")
    @PreAuthorize("hasAuthority('compliance:approve')")
    ErasureService.Approved approve(@AuthenticationPrincipal Jwt jwt, HttpServletRequest http, @PathVariable UUID id, @Valid @RequestBody(required = false) ApproveBody body,
                                    @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        UUID staff = UUID.fromString(jwt.getSubject());
        StepUpVerifier.StepUp su = stepUp.requireFor(stepUpToken, staff, ErasureService.STEP_UP_TARGET + id);
        return service.approve(staff, RequestMeta.clientIp(http), id, su.assertionId(), body == null ? null : body.note()).orThrow();
    }

    @GetMapping("/v1/privacy/requests/{id}/erasure-preview")
    @PreAuthorize("hasAuthority('compliance:view')")
    ErasureService.Preview preview(@PathVariable UUID id) {
        return service.preview(id);
    }
}

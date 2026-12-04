package com.nabd.hms.auth;

import com.nabd.hms.auth.dto.BreakGlassRemovedResponse;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PLT-012: staff whose emergency access was removed after a 'not justified' review, and putting it back. Same authority as removing it (staff:edit). */
@RestController
@RequestMapping("/v1/break-glass/removed")
class BreakGlassRestoreController {

    private final BreakGlassReviewService service;

    BreakGlassRestoreController(BreakGlassReviewService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('staff:edit')")
    BreakGlassRemovedResponse removed(@AuthenticationPrincipal Jwt jwt) {
        return service.removed(UUID.fromString(jwt.getClaimAsString("tenantId")));
    }

    @Idempotent
    @PostMapping("/{staffId}/restore")
    @PreAuthorize("hasAuthority('staff:edit')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void restore(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID staffId, HttpServletRequest http) {
        service.restore(jwt, staffId, RequestMeta.clientIp(http));
    }
}

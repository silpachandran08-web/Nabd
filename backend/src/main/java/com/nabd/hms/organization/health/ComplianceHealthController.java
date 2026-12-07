package com.nabd.hms.organization.health;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** ADM-033: the traffic-light card (owner: compliance:view). Read-only; the lights carry counts and plain words, never a patient. */
@RestController
class ComplianceHealthController {

    private final ComplianceHealthService service;

    ComplianceHealthController(ComplianceHealthService service) {
        this.service = service;
    }

    @GetMapping("/v1/setup/compliance-health")
    @PreAuthorize("hasAuthority('compliance:view')")
    ComplianceHealthService.Card card(@AuthenticationPrincipal Jwt jwt) {
        return service.card(UUID.fromString(jwt.getClaimAsString("tenantId")));
    }
}

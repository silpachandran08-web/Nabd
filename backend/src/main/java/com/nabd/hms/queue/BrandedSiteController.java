package com.nabd.hms.queue;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** ACC-047: owner settings for the clinic's branded booking page and widget. Reuses setup:edit (clinic setup). */
@RestController
class BrandedSiteController {

    private final BrandedSiteService service;

    BrandedSiteController(BrandedSiteService service) {
        this.service = service;
    }

    @GetMapping("/v1/booking-page")
    @PreAuthorize("hasAuthority('setup:view')") // the staff menu and screen are setup:view; only the edit controls and PUT need setup:edit
    BrandedSiteService.Settings get() {
        return service.get();
    }

    @PutMapping("/v1/booking-page")
    @PreAuthorize("hasAuthority('setup:edit')")
    BrandedSiteService.Settings put(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody BrandedSiteService.Request req) {
        return service.put(UUID.fromString(jwt.getSubject()), req);
    }
}

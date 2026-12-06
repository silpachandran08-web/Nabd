package com.nabd.hms.queue;

import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** ACC-051: whether this clinic is listed in the Nabd aggregator. Same permissions as the booking page (setup:view / setup:edit); the PUT is owner-only on the server. */
@RestController
class AggregatorListingController {

    private final AggregatorListingService service;

    AggregatorListingController(AggregatorListingService service) {
        this.service = service;
    }

    @GetMapping("/v1/aggregator/listing")
    @PreAuthorize("hasAuthority('setup:view')")
    AggregatorListingService.Listing get() {
        return service.get();
    }

    @PutMapping("/v1/aggregator/listing")
    @PreAuthorize("hasAuthority('setup:edit')")
    AggregatorListingService.Listing put(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody AggregatorListingService.Request req) {
        return service.put(UUID.fromString(jwt.getSubject()), req.listed());
    }
}

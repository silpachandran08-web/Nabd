package com.nabd.hms.engagement;

import com.nabd.hms.engagement.dto.ReviewSettingsRequest;
import com.nabd.hms.engagement.dto.ReviewSettingsResponse;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** COM-056: the clinic's Google review link, delay, cap and gating flag (owner.growth Reviews). */
@RestController
@RequestMapping("/v1/setup/review-settings")
public class ReviewSettingsController {

    private final ReviewService service;

    ReviewSettingsController(ReviewService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('setup:view')")
    public ReviewSettingsResponse get() {
        return service.get();
    }

    @PutMapping
    @PreAuthorize("hasAuthority('setup:edit')")
    public ReviewSettingsResponse put(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ReviewSettingsRequest req) {
        return service.put(UUID.fromString(jwt.getSubject()), req);
    }
}

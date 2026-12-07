package com.nabd.hms.platform.billing;

import com.nabd.hms.common.RequestMeta;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PLG-LIVE: the owner's subscription checkout (setup:edit + built-in Owner + single-use step-up) and the provider's signed webhook (public). */
@RestController
class PlatformCheckoutController {

    @Schema(name = "PlgCheckoutRequest")
    record StartRequest(@NotNull UUID planId) {
    }

    private final PlatformCheckoutService service;

    PlatformCheckoutController(PlatformCheckoutService service) {
        this.service = service;
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/v1/setup/subscription/checkout")
    @PreAuthorize("hasAuthority('setup:edit')")
    @ResponseStatus(HttpStatus.CREATED)
    PlatformCheckoutService.Started start(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody StartRequest req, HttpServletRequest http,
                                          @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        return service.start(UUID.fromString(jwt.getClaimAsString("tenantId")), UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req.planId(), stepUpToken);
    }

    @GetMapping("/v1/setup/subscription/checkout/{id}")
    @PreAuthorize("hasAuthority('setup:view')")
    PlatformCheckoutService.Status status(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return service.status(UUID.fromString(jwt.getClaimAsString("tenantId")), id);
    }

    /** Public: the provider cannot send our JWT; the HMAC of the raw body is the credential. The body is never logged. */
    @PostMapping("/v1/billing/subscription-webhooks/razorpay")
    ResponseEntity<Void> webhook(@RequestBody byte[] body, @RequestHeader(value = "X-Razorpay-Signature", required = false) String signature,
                                 @RequestHeader(value = "X-Razorpay-Event-Id", required = false) String eventId) {
        service.receive(body, signature, eventId);
        return ResponseEntity.ok().build();
    }
}

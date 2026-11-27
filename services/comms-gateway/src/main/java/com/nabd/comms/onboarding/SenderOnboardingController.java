package com.nabd.comms.onboarding;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;

/**
 * COM-017: Core is the only caller. It has already checked the owner, the step-up and the entitlement and sends the clinic it resolved.
 * The request carries Meta's single-use code, so no handler logs, echoes or stores the body; a response carries ids and statuses only.
 * shortcut: the shared comms.internal-token stands in for the mTLS aud=internal identity (PLT-009), as in SenderAdminController.
 */
@RestController
@RequestMapping("/internal/v1/senders/onboarding")
@ConditionalOnProperty("comms.meta.app-id")
class SenderOnboardingController {

    record SignupBody(String code, String phoneNumberId, String wabaId, List<TemplateBody> templates) {}

    record TemplateBody(String name, String language, String category, String body) {}

    private final SenderOnboardingService service;
    private final byte[] token;

    SenderOnboardingController(SenderOnboardingService service, @Value("${comms.internal-token:}") String token) {
        this.service = service;
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    SenderOnboardingService.Result start(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestHeader("X-Tenant-Id") UUID tenant,
                                         @RequestBody SignupBody b) {
        auth(t);
        try {
            return service.start(new SenderOnboardingService.Request(tenant, b.code(), b.phoneNumberId(), b.wabaId(),
                    b.templates() == null ? List.of() : b.templates().stream().map(x -> new MetaGraph.Template(x.name(), x.language(), x.category(), x.body())).toList()));
        } catch (SenderOnboardingService.OnboardingException e) {
            HttpStatus s = switch (e.code()) {
                case "SENDER_EXISTS" -> HttpStatus.CONFLICT;
                case "META_CODE_INVALID" -> HttpStatus.UNPROCESSABLE_ENTITY;
                case "META_UNAVAILABLE" -> HttpStatus.BAD_GATEWAY;
                default -> HttpStatus.BAD_REQUEST;
            };
            throw new ResponseStatusException(s, e.code());
        }
    }

    @GetMapping
    List<SenderOnboardingService.View> senders(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestHeader("X-Tenant-Id") UUID tenant) {
        auth(t);
        return service.views(tenant);
    }

    private void auth(String presented) {
        if (token.length == 0 || presented == null || !MessageDigest.isEqual(token, presented.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        }
    }
}

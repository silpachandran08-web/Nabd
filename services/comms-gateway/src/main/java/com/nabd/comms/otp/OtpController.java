package com.nabd.comms.otp;

import com.nabd.comms.inbox.InboxException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/**
 * COM-009: {@code POST /internal/v1/otp/send} and {@code GET /internal/v1/messages/{id}/status}. Callers: Core iam and patient-edge.
 * shortcut: a shared service token (comms.internal-token, blank = API closed), sent as X-Internal-Token (Core's inbox clients) or as
 * Authorization: Bearer (Core's OtpGatewayClient), stands in for the mTLS aud=internal identity; swap with PLT-009.
 */
@RestController
@ConditionalOnProperty("comms.field-key")
class OtpController {

    record SendRequest(UUID tenantId, String phoneE164, String code, String purpose, String language) {}

    private final OtpService otp;
    private final byte[] token;

    OtpController(OtpService otp, @Value("${comms.internal-token:}") String token) {
        this.otp = otp;
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/internal/v1/otp/send")
    @ResponseStatus(HttpStatus.ACCEPTED)
    OtpService.Sent send(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestHeader(value = "Authorization", required = false) String bearer,
                         @RequestBody SendRequest r) {
        auth(t, bearer);
        return otp.send(r.tenantId(), r.phoneE164(), r.code(), r.purpose(), r.language());
    }

    @GetMapping("/internal/v1/messages/{id}/status")
    OtpService.Status status(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestHeader(value = "Authorization", required = false) String bearer,
                             @RequestHeader(value = "X-Tenant-Id", required = false) UUID tenant, @PathVariable UUID id) {
        auth(t, bearer);
        return otp.status(tenant, id);
    }

    private void auth(String header, String bearer) {
        String presented = header != null ? header : bearer != null && bearer.startsWith("Bearer ") ? bearer.substring(7) : null;
        if (token.length == 0 || presented == null || !MessageDigest.isEqual(token, presented.getBytes(StandardCharsets.UTF_8))) {
            throw new InboxException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        }
    }

    @ExceptionHandler(InboxException.class)
    ResponseEntity<ProblemDetail> handle(InboxException e) {
        ProblemDetail p = ProblemDetail.forStatus(e.status());
        p.setTitle(e.code());
        p.setProperty("code", e.code());
        return ResponseEntity.status(e.status()).body(p);
    }
}

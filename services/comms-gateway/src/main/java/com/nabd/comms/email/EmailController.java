package com.nabd.comms.email;

import com.nabd.comms.inbox.InboxException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * COM-029. {@code POST /internal/v1/email/messages}: Core asks for an email (service token + tenant, like the SMS API). {@code PUT
 * /internal/v1/email/templates}: the clinic's own template, PHI-linted on save. {@code POST /internal/v1/email/suppressions:check}: is this
 * address undeliverable (the desk's flag on the patient file). {@code POST /v1/webhooks/email/{provider}}: bounce and complaint reports,
 * public, so the body must prove itself (SES: the SNS signature); persist-then-ack; 401 BAD_SIGNATURE otherwise. Addresses and bodies are never logged.
 */
@RestController
@ConditionalOnProperty({"comms.field-key", "comms.email.relay.url"})
class EmailController {

    record SendBody(String to, String templateKey, String language, List<String> params, String fromName, UUID patientRef, UUID requestId, Boolean subjectIsMinor) {}

    record CheckBody(String address) {}

    private static final int MAX_BODY_BYTES = 262_144;

    private final EmailService email;
    private final byte[] token;
    private final MeterRegistry meters;

    EmailController(EmailService email, @Value("${comms.internal-token:}") String token, MeterRegistry meters) {
        this.email = email;
        this.token = token.getBytes(StandardCharsets.UTF_8);
        this.meters = meters;
    }

    private void auth(String t) {
        if (token.length == 0 || t == null || !MessageDigest.isEqual(token, t.getBytes(StandardCharsets.UTF_8))) {
            throw new InboxException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        }
    }

    @PostMapping("/internal/v1/email/messages")
    @ResponseStatus(HttpStatus.ACCEPTED)
    EmailService.Sent send(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestHeader("X-Tenant-Id") UUID tenant, @RequestBody SendBody b) {
        auth(t);
        return email.send(tenant, new EmailService.SendRequest(b.to(), b.templateKey(), b.language(), b.params(), b.fromName(), b.patientRef(), b.requestId(), b.subjectIsMinor()));
    }

    @PutMapping("/internal/v1/email/templates")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void saveTemplate(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestHeader("X-Tenant-Id") UUID tenant, @RequestBody EmailService.TemplateBody b) {
        auth(t);
        email.saveTemplate(tenant, b);
    }

    @PostMapping("/internal/v1/email/suppressions:check")
    Map<String, Object> check(@RequestHeader(value = "X-Internal-Token", required = false) String t, @RequestBody CheckBody b) {
        auth(t);
        if (b.address() == null || b.address().isBlank()) {
            throw new InboxException(HttpStatus.BAD_REQUEST, "RECIPIENT_INVALID");
        }
        var reason = email.suppression(b.address());
        return reason.<Map<String, Object>>map(r -> Map.of("undeliverable", true, "reason", r)).orElse(Map.of("undeliverable", false));
    }

    /** Persist-then-ack: verify, store, answer 200; the status is applied by EmailService.drainEvents. */
    @PostMapping("/v1/webhooks/email/{provider}")
    ResponseEntity<Void> webhook(@PathVariable String provider, @RequestBody byte[] body) {
        if (!email.provider().name().equals(provider)) {
            return ResponseEntity.notFound().build();
        }
        if (body.length > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        }
        if (!email.provider().authentic(body)) {
            meters.counter("comms.email.webhook.rejected", "reason", "bad_signature").increment();
            throw new InboxException(HttpStatus.UNAUTHORIZED, "BAD_SIGNATURE");
        }
        List<EmailProvider.Event> evs;
        try {
            evs = email.provider().parseEvents(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build(); // authentic but not a notification: a retry cannot fix it
        }
        email.storeEvents(evs);
        return ResponseEntity.ok().build();
    }

    @ExceptionHandler(InboxException.class)
    ResponseEntity<ProblemDetail> handle(InboxException e) {
        ProblemDetail p = ProblemDetail.forStatus(e.status());
        p.setTitle(e.code());
        p.setProperty("code", e.code());
        return ResponseEntity.status(e.status()).body(p);
    }
}

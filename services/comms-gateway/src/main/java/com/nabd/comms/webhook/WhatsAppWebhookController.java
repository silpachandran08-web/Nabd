package com.nabd.comms.webhook;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * COM-015: Meta's status webhook on the gateway. Public, so the HMAC-SHA256 of the body with the Meta app secret
 * ({@code X-Hub-Signature-256: sha256=<hex>}) is the only proof; no secret configured means this endpoint does not exist.
 * Persist-then-ack: answer 200 once the status items are stored. Only 'statuses' and (COM-041) system changed-number notices are taken; other messages and template updates still
 * arrive at Core's receiver (the inbound pipeline is a later COM story), so which callback Meta points at is a deployment decision.
 * The body is never logged.
 */
@RestController
@RequestMapping("/v1/webhooks/whatsapp")
@ConditionalOnProperty({"comms.field-key", "comms.meta.webhook.app-secret"})
class WhatsAppWebhookController {

    private static final int MAX_BODY_BYTES = 1_048_576;

    private final WhatsAppStatusService statuses;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final byte[] appSecret;
    private final byte[] verifyToken;

    WhatsAppWebhookController(WhatsAppStatusService statuses, ObjectMapper json, MeterRegistry meters,
                              @Value("${comms.meta.webhook.app-secret}") String appSecret, @Value("${comms.meta.webhook.verify-token:}") String verifyToken) {
        this.statuses = statuses;
        this.json = json;
        this.meters = meters;
        this.appSecret = appSecret.getBytes(StandardCharsets.UTF_8);
        this.verifyToken = verifyToken.getBytes(StandardCharsets.UTF_8);
    }

    /** Subscription handshake: Meta sends hub.verify_token and expects hub.challenge echoed back. */
    @GetMapping
    ResponseEntity<String> verify(@RequestParam("hub.mode") String mode, @RequestParam("hub.verify_token") String token,
                                  @RequestParam("hub.challenge") String challenge) {
        if ("subscribe".equals(mode) && verifyToken.length > 0 && MessageDigest.isEqual(verifyToken, token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.ok(challenge);
        }
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @PostMapping
    ResponseEntity<Void> receive(@RequestBody byte[] body, @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature) {
        if (body.length > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        }
        if (signature == null || !MessageDigest.isEqual(("sha256=" + hmacHex(body)).getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8))) {
            meters.counter("comms.wa.webhook.rejected", "reason", "bad_signature").increment();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().build(); // signed but not JSON: a retry cannot fix it
        }
        statuses.store(root);
        return ResponseEntity.ok().build(); // anything but 2xx makes Meta retry the whole batch
    }

    private String hmacHex(byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(appSecret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}

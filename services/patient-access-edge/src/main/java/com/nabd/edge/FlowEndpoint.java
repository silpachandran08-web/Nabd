package com.nabd.edge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * COM-047: Meta's call to the pre-visit Flow's data endpoint. Only the Meta app can call it: the HMAC-SHA256 of the raw body under the
 * app secret ({@code X-Hub-Signature-256}) is checked first (432 on a bad or missing one, nothing is decrypted), then the body is
 * opened with the private key from the secret store (421 when that fails, so Meta refreshes the public key) and the answer is sealed
 * with the same AES key. Absent unless both the key and the app secret are configured. Bodies are never logged.
 */
@RestController
@ConditionalOnProperty({"edge.flow.private-key", "edge.flow.app-secret"})
class FlowEndpoint {

    static final int MAX_BODY = 64 * 1024;

    private final FlowCrypto crypto;
    private final VisitIntakeFlow flow;
    private final ObjectMapper json;
    private final byte[] appSecret;

    FlowEndpoint(FlowCrypto crypto, VisitIntakeFlow flow, ObjectMapper json, @Value("${edge.flow.app-secret}") String appSecret) {
        this.crypto = crypto;
        this.flow = flow;
        this.json = json;
        this.appSecret = appSecret.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping(path = "/public/v1/flows/visit-intake", produces = MediaType.TEXT_PLAIN_VALUE)
    ResponseEntity<String> receive(@RequestBody byte[] body, @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature) {
        if (body.length > MAX_BODY) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        }
        if (signature == null || !MessageDigest.isEqual(("sha256=" + hmacHex(body)).getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(432).build(); // Meta's code for a failed signature check
        }
        FlowCrypto.Opened opened;
        try {
            opened = crypto.open(body);
        } catch (FlowCrypto.CannotOpen e) {
            return ResponseEntity.status(421).build(); // Meta's code for "cannot decrypt: fetch the public key again"
        }
        Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("version", opened.body().path("version").asString("3.0"));
        answer.putAll(flow.handle(opened.body()));
        return ResponseEntity.ok(crypto.seal(opened, json.writeValueAsString(answer)));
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

    @Configuration
    @ConditionalOnProperty({"edge.flow.private-key", "edge.flow.app-secret"})
    static class Wiring {

        @Bean
        FlowCrypto flowCrypto(@Value("${edge.flow.private-key}") String key, ObjectMapper json) {
            return new FlowCrypto(key, json);
        }

        /** Meta serves Flow media from its own CDN hosts only; the list is configuration, not code. */
        @Bean
        FlowMedia flowMedia(@Value("${edge.flow.media-hosts:whatsapp.net,fbcdn.net}") List<String> hosts) {
            return new FlowMedia(hosts, FlowMedia.httpFetcher());
        }

        @Bean
        VisitIntakeFlow visitIntakeFlow(CoreClient core, CommsClient comms, FlowMedia media) {
            return new VisitIntakeFlow(core, comms, media);
        }
    }
}

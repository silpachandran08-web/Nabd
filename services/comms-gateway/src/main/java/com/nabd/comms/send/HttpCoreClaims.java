package com.nabd.comms.send;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Core's GET /internal/v1/notification-requests/{id} read for intake. shortcut: shared service token like {@code HttpClaimCheck}, swap for mTLS (PLT-009). */
public class HttpCoreClaims implements NotificationIntake.Core {

    private final RestClient http;
    private final String token;

    public HttpCoreClaims(String baseUrl, String token) {
        var f = new JdkClientHttpRequestFactory();
        f.setReadTimeout(Duration.ofSeconds(3));
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(f).build();
        this.token = token;
    }

    @Override
    public Optional<NotificationIntake.Claim> claim(UUID requestId) {
        JsonNode r;
        try {
            r = http.get().uri("/internal/v1/notification-requests/{id}", requestId).header("X-Internal-Token", token).retrieve().body(JsonNode.class);
        } catch (HttpClientErrorException.Gone | HttpClientErrorException.NotFound e) {
            return Optional.empty();
        }
        if (r == null) {
            throw new IllegalStateException("empty claim answer");
        }
        List<String> params = new ArrayList<>();
        r.path("params").forEach(n -> params.add(n.asString()));
        JsonNode rec = r.path("recipient");
        return Optional.of(new NotificationIntake.Claim(r.path("remote").asBoolean(false), r.path("templateKey").asString(null), r.path("language").asString("en"), params,
                rec.path("phoneE164").asString(null), rec.hasNonNull("patientId") ? UUID.fromString(rec.path("patientId").asString()) : null,
                r.hasNonNull("notBefore") ? Instant.parse(r.path("notBefore").asString()) : null, r.hasNonNull("notAfter") ? Instant.parse(r.path("notAfter").asString()) : null,
                r.path("subjectIsMinor").asBoolean(false)));
    }
}

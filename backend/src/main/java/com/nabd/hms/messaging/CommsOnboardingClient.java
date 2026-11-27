package com.nabd.hms.messaging;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.shared.integration.ResilientHttpClient;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.List;
import java.util.UUID;

/**
 * COM-017: {gateway}/internal/v1/senders/onboarding. The signup body carries Meta's single-use code, so nothing here logs, echoes
 * or keeps a body, and a failure is reported by status only. Never called inside a transaction (ExternalIoBoundaryTest).
 * shortcut: X-Internal-Token stands in for the mTLS aud=internal identity, as in {@link CommsSenderClient}.
 */
@Component
class CommsOnboardingClient {

    record Template(String name, String language, String category, String body) {
    }

    record Signup(String code, String phoneNumberId, String wabaId, List<Template> templates) {
    }

    record Started(UUID senderAccountId, String status) {
    }

    /** Fields the gateway adds beyond these are ignored. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    record Sender(UUID id, String kind, String displayPhone, String displayName, String status, String qualityRating, String tier,
                  Integer templatesSubmitted, Integer templatesTotal) {
    }

    private final RestClient http;
    private final String token;
    private final boolean configured;

    CommsOnboardingClient(CommsGatewayProperties props, ResilientHttpClient integration) {
        this.configured = props.baseUrl() != null && !props.baseUrl().isBlank();
        RestClient.Builder b = integration.builder(OtpGatewayClient.PROVIDER);
        if (configured) b.baseUrl(props.baseUrl());
        this.http = b.build();
        this.token = props.serviceToken() == null ? "" : props.serviceToken();
    }

    Started start(UUID tenantId, Signup body) {
        return call(() -> http.post().uri("/internal/v1/senders/onboarding").header("X-Tenant-Id", tenantId.toString()).header("X-Internal-Token", token)
                .body(body).retrieve().body(Started.class));
    }

    List<Sender> senders(UUID tenantId) {
        Sender[] r = call(() -> http.get().uri("/internal/v1/senders/onboarding").header("X-Tenant-Id", tenantId.toString()).header("X-Internal-Token", token)
                .retrieve().body(Sender[].class));
        return r == null ? List.of() : List.of(r);
    }

    private <T> T call(java.util.function.Supplier<T> request) {
        if (!configured || token.isBlank()) throw unavailable();
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            int s = e.getStatusCode().value();
            if (s == 409) {
                throw new ApiException(HttpStatus.CONFLICT, "sender-exists", "SENDER_EXISTS", "This clinic already has its own WhatsApp number, or the number belongs to another clinic.");
            }
            if (s == 422) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "meta-code-invalid", "META_CODE_INVALID", "Meta did not accept the sign-in. Start the connection again.");
            }
            throw unavailable();
        } catch (RestClientException | com.nabd.hms.shared.integration.CircuitOpenException e) {
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "messaging-unavailable", "WhatsApp status unavailable",
                "The WhatsApp connection could not be reached right now. Try again in a minute.");
    }
}

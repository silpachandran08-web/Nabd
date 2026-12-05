package com.nabd.hms.messaging;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.shared.integration.CircuitOpenException;
import com.nabd.hms.shared.integration.ResilientHttpClient;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;

/**
 * COM-030/031/032: {gateway}/internal/v1/inbox/** for /v1/inbox. Core has already checked the permission; the tenant and the acting
 * staff member travel as headers, never a staff token. Never called inside a transaction, never logs a body (message text is PHI).
 * A Comms refusal keeps its status and its `code` (SESSION_WINDOW_CLOSED, OPTED_OUT, ...) so the screen can react; anything else is 503.
 * shortcut: X-Internal-Token stands in for the mTLS aud=internal identity, as in {@link CommsSenderClient} (PLT-009).
 */
@Component
class CommsInboxClient {

    private final RestClient http;
    private final String token;
    private final boolean configured;
    private final ObjectMapper json;

    CommsInboxClient(CommsGatewayProperties props, ResilientHttpClient integration, ObjectMapper json) {
        this.configured = props.baseUrl() != null && !props.baseUrl().isBlank();
        RestClient.Builder b = integration.builder(OtpGatewayClient.PROVIDER);
        if (configured) b.baseUrl(props.baseUrl());
        this.http = b.build();
        this.token = props.serviceToken() == null ? "" : props.serviceToken();
        this.json = json;
    }

    <T> T call(HttpMethod method, String path, UUID tenant, UUID staff, String idempotencyKey, Object body, ParameterizedTypeReference<T> type, Object... uriVars) {
        if (!configured || token.isBlank()) throw unavailable();
        try {
            RestClient.RequestBodySpec r = http.method(method).uri("/internal/v1/inbox" + path, uriVars).header("X-Tenant-Id", tenant.toString())
                    .header("X-Internal-Token", token);
            if (staff != null) r.header("X-Staff-Id", staff.toString());
            if (idempotencyKey != null && !idempotencyKey.isBlank()) r.header("Idempotency-Key", idempotencyKey);
            if (body != null) r.body(body);
            return r.retrieve().body(type);
        } catch (RestClientResponseException e) {
            throw refused(e);
        } catch (RestClientException | CircuitOpenException e) {
            org.slf4j.LoggerFactory.getLogger(CommsInboxClient.class).warn("inbox gateway call failed: {}", e.getClass().getSimpleName() + " " + String.valueOf(e.getMessage()) + " cause=" + (e.getCause() == null ? "" : e.getCause().getClass().getSimpleName() + " " + String.valueOf(e.getCause().getMessage()).split("\\n")[0]).replaceAll("[0-9a-f]{8}-[0-9a-f-]{27}", "<id>"));
            throw unavailable();
        }
    }

    private ApiException refused(RestClientResponseException e) {
        int s = e.getStatusCode().value();
        if (s == 401 || s >= 500) return unavailable(); // our token was refused or Comms failed: not the staff member's mistake
        String code = "REFUSED";
        try {
            String c = json.readTree(e.getResponseBodyAsString()).path("code").asString("");
            if (c.matches("[A-Z][A-Z0-9_]{1,60}")) code = c;
        } catch (RuntimeException ignored) { // an unreadable body keeps the generic code
        }
        return new ApiException(HttpStatus.valueOf(s), "inbox-" + code.toLowerCase().replace('_', '-'), code, code.toLowerCase().replace('_', ' '), Map.of("code", code));
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "messaging-unavailable", "WhatsApp inbox unavailable",
                "The WhatsApp inbox could not be reached right now. Try again in a minute.");
    }
}

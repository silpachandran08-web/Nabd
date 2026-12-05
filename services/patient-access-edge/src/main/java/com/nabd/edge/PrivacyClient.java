package com.nabd.edge;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** PLT-047: Core's POST /internal/v1/tenants/{tid}/privacy/requests. Core decides who may ask for whom; the Edge only relays and maps the refusal. */
@Component
public class PrivacyClient {

    private final Http http;
    private final String base;
    private final ObjectMapper json;

    PrivacyClient(EdgeProperties p, ObjectMapper json) {
        this.http = new Http(p.coreTimeoutMs(), p.coreToken());
        this.base = p.coreUrl();
        this.json = json;
    }

    /** COM-051: caseRef and dueAt (ISO instant) are what the patient is shown; either may be blank when Core did not send it. */
    public record Created(String requestId, String caseRef, String dueAt) {
    }

    /**
     * details: the patient's own words for a correction (never logged, never kept in the conversation); null otherwise.
     * Throws Http.UpstreamStatusException: 400 (details missing), 403 PROXY_NOT_APPROVED / PHONE_NOT_VERIFIED, 404 PATIENT_NOT_FOUND, 409 OPEN_REQUEST_EXISTS (anything 5xx is an outage).
     */
    public Created request(UUID tenantId, String personRef, String phoneHash, String type, String details, String idempotencyKey) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("personRef", personRef);
        body.put("phoneHash", phoneHash);
        body.put("type", type);
        if (details != null) {
            body.put("details", details);
        }
        var n = json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/privacy/requests", json.writeValueAsString(body), idempotencyKey));
        return new Created(n.path("requestId").asString(""), n.path("caseRef").asString(""), n.path("dueAt").asString(""));
    }

    /** COM-051: 'Stop marketing' / 'Withdraw consent for messages' (purpose marketing | messaging); no code first, like a STOP. 404 PATIENT_NOT_FOUND. */
    public void withdrawConsent(UUID tenantId, String phoneHash, String purpose, String idempotencyKey) {
        http.post(base + "/internal/v1/tenants/" + tenantId + "/privacy/consent-withdrawals",
                json.writeValueAsString(Map.of("phoneHash", phoneHash, "purpose", purpose)), idempotencyKey);
    }
}

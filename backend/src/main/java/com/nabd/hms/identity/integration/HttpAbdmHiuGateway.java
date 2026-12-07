package com.nabd.hms.identity.integration;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.identity.api.AbdmHiuGateway;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * IDC-059: the HIU calls over the ABDM v3 gateway. shortcut: body shapes follow the published v3 consent-init / fetch / health-information request contracts, not
 * a recording of the sandbox; the paths stay blank in config until the sandbox contract is confirmed (DEP-05, M3 test sheet).
 */
@Component
class HttpAbdmHiuGateway implements AbdmHiuGateway {

    private final HttpAbdmGateway base;
    private final AbdmHiuProperties paths;
    private final Clock clock;

    HttpAbdmHiuGateway(HttpAbdmGateway base, AbdmHiuProperties paths, Clock clock) {
        this.base = base;
        this.paths = paths;
        this.clock = clock;
    }

    @Override
    public void requestConsent(UUID requestId, String hiuId, String patientAbhaAddress, String requesterName, String purposeCode, List<String> hiTypes, Instant from, Instant to,
                               Instant dataEraseAt) {
        Map<String, Object> permission = new LinkedHashMap<>();
        permission.put("accessMode", "VIEW");
        permission.put("dateRange", Map.of("from", from.toString(), "to", to.toString()));
        permission.put("dataEraseAt", dataEraseAt.toString());
        permission.put("frequency", Map.of("unit", "HOUR", "value", 1, "repeats", 0));
        Map<String, Object> consent = new LinkedHashMap<>();
        consent.put("purpose", Map.of("code", purposeCode));
        consent.put("patient", Map.of("id", patientAbhaAddress));
        consent.put("hiu", Map.of("id", hiuId));
        consent.put("requester", Map.of("name", requesterName));
        consent.put("hiTypes", hiTypes);
        consent.put("permission", permission);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId.toString());
        body.put("timestamp", clock.instant().toString());
        body.put("consent", consent);
        base.call(paths.consentInitPath(), body, true, requestId);
    }

    @Override
    public void fetchConsent(UUID requestId, String consentId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId.toString());
        body.put("timestamp", clock.instant().toString());
        body.put("consentId", consentId);
        base.call(paths.consentFetchPath(), body, true, requestId);
    }

    @Override
    public void requestHealthInformation(UUID requestId, String consentId, Instant from, Instant to, String publicKey, String nonce, Instant keyExpiry) {
        if (paths.dataPushUrl().isBlank()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "abdm-not-configured", "ABDM unavailable", "The ABDM service cannot be reached right now; try again later.");
        }
        Map<String, Object> dh = new LinkedHashMap<>();
        dh.put("expiry", keyExpiry.toString());
        dh.put("parameters", "Curve25519/32byte random key");
        dh.put("keyValue", publicKey);
        Map<String, Object> km = new LinkedHashMap<>();
        km.put("cryptoAlg", "ECDH");
        km.put("curve", "Curve25519");
        km.put("dhPublicKey", dh);
        km.put("nonce", nonce);
        Map<String, Object> hi = new LinkedHashMap<>();
        hi.put("consent", Map.of("id", consentId));
        hi.put("dateRange", Map.of("from", from.toString(), "to", to.toString()));
        hi.put("dataPushUrl", paths.dataPushUrl());
        hi.put("keyMaterial", km);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId.toString());
        body.put("timestamp", clock.instant().toString());
        body.put("hiRequest", hi);
        base.call(paths.healthInformationRequestPath(), body, true, requestId);
    }

    @Override
    public void acknowledgeConsentNotification(String requestId, String consentRequestId, List<String> consentIds) {
        List<Map<String, Object>> ack = new ArrayList<>();
        for (String id : consentIds) ack.add(Map.of("status", "OK", "consentId", id));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("acknowledgement", ack);
        body.put("response", Map.of("requestId", requestId));
        base.call(paths.onNotifyPath(), body, true);
    }
}

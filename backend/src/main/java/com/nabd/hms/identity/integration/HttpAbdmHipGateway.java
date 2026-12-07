package com.nabd.hms.identity.integration;

import com.nabd.hms.identity.api.AbdmHipGateway;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * IDC-058: the HIP answers over the ABDM v3 gateway. shortcut: body shapes follow the published v3 on-notify / on-request / health-information notify
 * contracts, not a recording of the sandbox; the paths stay blank in config until the sandbox contract is confirmed (DEP-05, M2 test sheet).
 */
@Component
class HttpAbdmHipGateway implements AbdmHipGateway {

    private final HttpAbdmGateway base;
    private final AbdmHipProperties paths;
    private final Clock clock;

    HttpAbdmHipGateway(HttpAbdmGateway base, AbdmHipProperties paths, Clock clock) {
        this.base = base;
        this.paths = paths;
        this.clock = clock;
    }

    @Override
    public void acknowledgeConsent(String requestId, String consentId, boolean accepted) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("acknowledgement", Map.of("status", accepted ? "OK" : "ERROR", "consentId", consentId));
        if (!accepted) body.put("error", Map.of("code", 1000, "message", "The consent could not be recorded."));
        body.put("response", Map.of("requestId", requestId));
        base.call(paths.onNotifyPath(), body, true);
    }

    @Override
    public void acknowledgeHealthInformationRequest(String requestId, String transactionId, boolean accepted) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("hiRequest", Map.of("transactionId", transactionId, "sessionStatus", accepted ? "ACKNOWLEDGED" : "ERRORED"));
        if (!accepted) body.put("error", Map.of("code", 1000, "message", "The request cannot be served."));
        body.put("response", Map.of("requestId", requestId));
        base.call(paths.onRequestPath(), body, true);
    }

    @Override
    public void notifyTransfer(String consentId, String transactionId, String hipId, boolean transferred, List<String> careContextReferences, String description) {
        List<Map<String, Object>> responses = new ArrayList<>();
        for (String c : careContextReferences) {
            responses.add(Map.of("careContextReference", c, "hiStatus", transferred ? "OK" : "ERRORED", "description", description == null ? "" : description));
        }
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("sessionStatus", transferred ? "TRANSFERRED" : "FAILED");
        status.put("hipId", hipId);
        status.put("statusResponses", responses);
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("consentId", consentId);
        n.put("transactionId", transactionId);
        n.put("doneAt", clock.instant().toString());
        n.put("notifier", Map.of("type", "HIP", "id", hipId));
        n.put("statusNotification", status);
        base.call(paths.transferNotifyPath(), Map.of("notification", n), true);
    }
}

package com.nabd.hms.messaging;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.messaging.api.ClinicalThreadReplies;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** CLN-016: {@link ClinicalThreadReplies} over {@link CommsInboxClient} (the same internal inbox API the reception inbox uses). */
@Component
class ClinicalThreadRepliesImpl implements ClinicalThreadReplies {

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Sent(UUID messageId, String status) {}

    private static final ParameterizedTypeReference<Sent> SENT = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<Object> ANY = new ParameterizedTypeReference<>() {};

    private final CommsInboxClient comms;

    ClinicalThreadRepliesImpl(CommsInboxClient comms) {
        this.comms = comms;
    }

    @Override
    public UUID sendTemplate(UUID tenant, UUID staff, UUID threadId, UUID templateId, String idempotencyKey) {
        return id(comms.call(HttpMethod.POST, "/threads/" + threadId + "/template-sends", tenant, staff, idempotencyKey, Map.of("templateId", templateId), SENT));
    }

    @Override
    public UUID sendText(UUID tenant, UUID staff, UUID threadId, String text, String idempotencyKey) {
        return id(comms.call(HttpMethod.POST, "/threads/" + threadId + "/replies", tenant, staff, idempotencyKey, Map.of("text", text), SENT));
    }

    @Override
    public void pushRoutingRules(UUID tenant, List<String> keywords, List<String> urgentKeywords) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keywords", keywords);
        body.put("urgentKeywords", urgentKeywords);
        comms.call(HttpMethod.PUT, "/clinical-rules", tenant, null, null, body, ANY);
    }

    private static UUID id(Sent s) {
        if (s == null || s.messageId() == null) throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "messaging-unavailable", "WhatsApp inbox unavailable", "The reply could not be confirmed. Try again in a minute.");
        return s.messageId();
    }
}

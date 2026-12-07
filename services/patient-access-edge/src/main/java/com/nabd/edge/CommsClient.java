package com.nabd.edge;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Comms Gateway API: message content is fetched on demand (events carry ids only) and never stored by the Edge. */
@Component
public class CommsClient {

    /** In-memory only. buttonPayload is the signed token (ButtonTokens), null for free text. COM-041: for Meta's system messages kind is
     * "system" and systemType Meta's type ("user_changed_number"); waIdHash is the SHA-256 of the sender's WhatsApp user id (null when
     * Comms does not relay it). */
    public record Inbound(String kind, String text, String buttonPayload, String contactHash, String systemType, String waIdHash) {
    }

    private final Http http;
    private final String base;
    private final ObjectMapper json;
    private final String commsToken;

    CommsClient(EdgeProperties p, ObjectMapper json) {
        this.http = new Http(p.coreTimeoutMs(), p.commsToken());
        this.base = p.commsUrl();
        this.json = json;
        this.commsToken = p.commsToken();
    }

    public Inbound fetch(UUID tenantId, String messageId) {
        JsonNode n = json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/messages/" + messageId));
        String button = n.path("buttonPayload").asString("");
        String system = n.path("systemType").asString(""), waId = n.path("waIdHash").asString("");
        return new Inbound(n.path("kind").asString("text"), n.path("text").asString(""), button.isEmpty() ? null : button,
                n.path("contactHash").asString(""), system.isEmpty() ? null : system, waId.isEmpty() ? null : waId);
    }

    /** An interactive reply button: id is the signed payload that comes back in Inbound.buttonPayload. */
    public record SignedButton(String id, String title) {
    }

    public void send(UUID tenantId, String channel, String contactHash, String text) {
        send(tenantId, channel, contactHash, text, java.util.List.of());
    }

    public void send(UUID tenantId, String channel, String contactHash, String text, java.util.List<SignedButton> buttons) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("channel", channel);
        m.put("contactHash", contactHash);
        m.put("text", text);
        if (!buttons.isEmpty()) {
            // WhatsApp reply buttons are at most 3; more options go out as a list message (max 10 rows), same id/title pairs
            m.put(buttons.size() > 3 ? "rows" : "buttons", buttons.stream().map(b -> Map.of("id", b.id(), "title", b.title())).toList());
        }
        http.post(base + "/internal/v1/tenants/" + tenantId + "/messages", json.writeValueAsString(m));
    }

    /** ACC-047: the page's one-time code, SMS through the Comms Gateway's SMS endpoint (the raw number goes straight to Comms and is never stored here).
     * WhatsApp-first is a Comms Gateway change that does not exist yet (flagged in the ACC-047 report). */
    public void sendOtp(UUID tenantId, String phone, String code) {
        http.post(base + "/internal/v1/sms/messages", json.writeValueAsString(Map.of("to", phone, "text", "Your Nabd booking code is " + code + ". It expires in 10 minutes.")),
                Map.of("X-Internal-Token", commsToken, "X-Tenant-Id", tenantId.toString()));
    }

    /** ACC-043 dependency: the verified WhatsApp number of a contact, for creating the patient (the Edge never stores it). Comms must serve
     * GET /internal/v1/tenants/{tid}/contacts/{contactHash}/phone -> {"phone":"+91..."}; null when it does not know the contact. */
    public String verifiedPhone(UUID tenantId, String contactHash) {
        try {
            String p = json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/contacts/" + contactHash + "/phone")).path("phone").asString("");
            return p.isEmpty() ? null : p;
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 404) {
                return null;
            }
            throw e;
        }
    }

    /** COM-047: the Gateway's answer for one Flow photo: STORED (mediaRef set), UNSUPPORTED or QUARANTINED. */
    public record FlowUpload(String outcome, String mediaRef) {
    }

    public FlowUpload uploadFlowMedia(UUID tenantId, byte[] bytes, String mime) {
        JsonNode n = json.readTree(http.postBytes(base + "/internal/v1/inbox/flow-media?mime=" + java.net.URLEncoder.encode(mime, java.nio.charset.StandardCharsets.UTF_8), bytes,
                Map.of("X-Internal-Token", commsToken, "X-Tenant-Id", tenantId.toString())));
        String ref = n.path("mediaRef").asString("");
        return new FlowUpload(n.path("outcome").asString("UNSUPPORTED"), ref.isEmpty() ? null : ref);
    }
}

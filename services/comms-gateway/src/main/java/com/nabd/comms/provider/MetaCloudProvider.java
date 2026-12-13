package com.nabd.comms.provider;

import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * COM-007: the production {@link Provider}, one instance per sender (it holds that sender's business token). Sends an approved template
 * through the Cloud API {@code POST /{phone-number-id}/messages}. Outcome mapping drives {@code SenderLoop}: 429 or error 130429 / 80007 =
 * {@link Provider.RateLimited} (bucket shrinks, nothing dropped); timeout, 5xx, or an auth failure (401, error 190: the sender's token needs
 * rotation, every message would fail the same way) = {@link Provider.Transient}; any other 4xx = {@link Provider.Rejected} with Meta's code.
 * The token travels only in the Authorization header; no request or response body, recipient or token is put in an exception or a log line.
 * NOT run against Meta in this repo (needs the Meta app, see COM-017 report); covered against a local HTTP double.
 */
public class MetaCloudProvider implements Provider {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final RestClient http;
    private final String token;

    public MetaCloudProvider(String baseUrl, String version, String accessToken) {
        var f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(Duration.ofSeconds(3));
        f.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder().baseUrl(baseUrl + "/" + version).requestFactory(f).build();
        this.token = accessToken;
    }

    @Override
    public SendResult send(OutboundRequest r) {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("name", r.templateName());
        template.put("language", Map.of("code", r.language() == null ? "en" : r.language()));
        List<Object> components = new ArrayList<>();
        if (r.params() != null && !r.params().isEmpty()) {
            List<Map<String, String>> ps = new ArrayList<>();
            r.params().forEach(p -> ps.add(Map.of("type", "text", "text", p)));
            components.add(Map.of("type", "body", "parameters", ps));
            if (r.copyCodeButton()) { // COM-009: an AUTHENTICATION template's copy-code button is a url button that repeats the code
                components.add(Map.of("type", "button", "sub_type", "url", "index", "0", "parameters", List.of(Map.of("type", "text", "text", r.params().get(0)))));
            }
        }
        if (r.flowToken() != null) { // COM-047: the Flow button of the pre-visit form carries the single-use token the Edge's endpoint will see
            components.add(Map.of("type", "button", "sub_type", "flow", "index", "0",
                    "parameters", List.of(Map.of("type", "action", "action", Map.of("flow_token", r.flowToken())))));
        }
        for (int i = 0; i < r.buttonPayloads().size(); i++) { // COM-043: Confirm / Reschedule / Cancel quick replies; the tap comes back with this signed payload
            components.add(Map.of("type", "button", "sub_type", "quick_reply", "index", String.valueOf(i),
                    "parameters", List.of(Map.of("type", "payload", "payload", r.buttonPayloads().get(i)))));
        }
        if (!components.isEmpty()) {
            template.put("components", components);
        }
        Map<String, Object> body = Map.of("messaging_product", "whatsapp", "to", digits(r.to()), "type", "template", "template", template);
        try {
            JsonNode ok = http.post().uri("/{id}/messages", r.phoneNumberId()).header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(JsonNode.class);
            String wamid = ok == null ? "" : ok.path("messages").path(0).path("id").asString("");
            return wamid.isBlank() ? new Transient("no-message-id") : new Accepted(wamid); // 2xx without an id: unknown outcome, retry
        } catch (RestClientResponseException e) {
            return classify(e.getStatusCode().value(), e.getResponseBodyAsString());
        } catch (ResourceAccessException e) {
            return new Transient("timeout");
        } catch (RestClientException e) {
            return new Transient("client-error");
        }
    }

    static SendResult classify(int status, String errorBody) {
        String code = String.valueOf(status);
        try {
            JsonNode c = JSON.readTree(errorBody).path("error").path("code");
            if (c.isNumber()) {
                code = c.asString();
            }
        } catch (RuntimeException ignored) {
            // not JSON: keep the HTTP status as the code
        }
        if (status == 429 || "130429".equals(code) || "80007".equals(code)) {
            return new RateLimited(code);
        }
        if (status >= 500 || status == 401 || "190".equals(code)) {
            return new Transient(code);
        }
        return new Rejected(code);
    }

    @Override
    public PhoneStatus phoneStatus(String phoneNumberId) {
        try {
            JsonNode r = http.get().uri(u -> u.path("/{id}").queryParam("fields", "quality_rating,messaging_limit_tier").build(phoneNumberId))
                    .header("Authorization", "Bearer " + token).retrieve().body(JsonNode.class);
            return new PhoneStatus(r == null ? "UNKNOWN" : r.path("quality_rating").asString("UNKNOWN"), r == null ? null : r.path("messaging_limit_tier").asString(null));
        } catch (RestClientException e) {
            return new PhoneStatus("UNKNOWN", null);
        }
    }

    /** The Cloud API wants the number without '+' and separators. */
    private static String digits(String to) {
        return to == null ? "" : to.replaceAll("\\D", "");
    }
}

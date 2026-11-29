package com.nabd.comms.onboarding;

import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * COM-017: the real Graph API client. The app secret and every business token are sent in a form body or an Authorization header, never in a URL,
 * and a failure carries only the HTTP status: no response body, no request body, no token is ever put in an exception or a log line.
 * NOT run against Meta in this repo: needs the Meta app (Tech Provider or BSP, RM D8); see the story report.
 */
public class HttpMetaGraph implements MetaGraph {

    private static final int ALREADY_EXISTS = 2388024; // Meta error_subcode: a template with this name and language exists

    private final RestClient http;
    private final String appId;
    private final String appSecret;

    public HttpMetaGraph(String baseUrl, String version, String appId, String appSecret) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(Duration.ofSeconds(3));
        f.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder().baseUrl(baseUrl + "/" + version).requestFactory(f).build();
        this.appId = appId;
        this.appSecret = appSecret;
    }

    @Override
    public String exchangeCode(String code) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("client_id", appId);
        form.add("client_secret", appSecret);
        form.add("code", code);
        JsonNode r = call(() -> http.post().uri("/oauth/access_token").contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().body(JsonNode.class));
        String token = r == null || r.path("access_token").asString("").isBlank() ? null : r.path("access_token").asString();
        if (token == null) {
            throw new MetaException("no token in the exchange answer", 502, false);
        }
        return token;
    }

    @Override
    public void registerPhone(String token, String phoneNumberId, String pin) {
        call(() -> http.post().uri("/{id}/register", phoneNumberId).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("messaging_product", "whatsapp", "pin", pin)).retrieve().toBodilessEntity());
    }

    @Override
    public void subscribeApp(String token, String wabaId) {
        call(() -> http.post().uri("/{id}/subscribed_apps", wabaId).header("Authorization", "Bearer " + token).retrieve().toBodilessEntity());
    }

    @Override
    public PhoneInfo phoneInfo(String token, String phoneNumberId) {
        JsonNode r = call(() -> http.get().uri(u -> u.path("/{id}").queryParam("fields", "display_phone_number,verified_name,name_status,code_verification_status,status")
                .build(phoneNumberId)).header("Authorization", "Bearer " + token).retrieve().body(JsonNode.class));
        if (r == null) {
            throw new MetaException("empty phone answer", 502, false);
        }
        return new PhoneInfo(r.path("display_phone_number").asString(null), r.path("verified_name").asString(null), r.path("name_status").asString(null),
                r.path("code_verification_status").asString(null), r.path("status").asString(null));
    }

    @Override
    public String createTemplate(String token, String wabaId, Template t) {
        try {
            JsonNode r = call(() -> http.post().uri("/{id}/message_templates", wabaId).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("name", t.name(), "language", t.language(), "category", t.category(), "components", List.of(bodyComponent(t.body()))))
                    .retrieve().body(JsonNode.class));
            return r == null ? null : r.path("id").asString(null);
        } catch (AlreadyExists e) {
            return null;
        }
    }

    /** Meta wants sample values for a body with {{n}} slots; they are placeholders, never patient data. */
    static Map<String, Object> bodyComponent(String text) {
        long slots = java.util.regex.Pattern.compile("\\{\\{[0-9]+}}").matcher(text).results().count();
        if (slots == 0) return Map.of("type", "BODY", "text", text);
        List<String> samples = java.util.stream.IntStream.rangeClosed(1, (int) slots).mapToObj(i -> "sample" + i).toList();
        return Map.of("type", "BODY", "text", text, "example", Map.of("body_text", List.of(samples)));
    }

    private static final class AlreadyExists extends RuntimeException {
        AlreadyExists() {
            super(null, null, false, false);
        }
    }

    private <T> T call(java.util.function.Supplier<T> request) {
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            if (status == 400 && subcode(e) == ALREADY_EXISTS) {
                throw new AlreadyExists();
            }
            throw new MetaException("graph api answered " + status, status, status >= 400 && status < 500 && status != 429);
        } catch (RestClientException e) { // timeout, connection refused
            throw new MetaException("graph api unreachable", 503, false);
        }
    }

    private static int subcode(RestClientResponseException e) {
        try {
            return new tools.jackson.databind.ObjectMapper().readTree(e.getResponseBodyAsString()).path("error").path("error_subcode").asInt(0);
        } catch (RuntimeException ignore) {
            return 0;
        }
    }
}

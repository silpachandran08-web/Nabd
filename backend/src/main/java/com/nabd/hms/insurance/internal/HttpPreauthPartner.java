package com.nabd.hms.insurance.internal;

import com.nabd.hms.insurance.api.PreauthGateway;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.shared.integration.ResilientHttpClient;
import com.nabd.hms.shared.secrets.SecretResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * FIN-037: the pre-auth adapter for the NHCX scheme through the contracted middleware partner (DEC-31). Calls go through
 * {@link ResilientHttpClient} (provider "preauth-partner"); the API key and the webhook HMAC key come from the platform secret store.
 * A blank base-url means "not configured": every call is "unavailable" and the request stays queued. Nothing here logs a body.
 * shortcut: the request/response contract follows the FHIR Claim / ClaimResponse resources and a recorded fixture; the partner's
 * sandbox contract and the NHCX profile's outcome codes are confirmed when the partner is signed (DEC-31, needs external action).
 */
@Component
class HttpPreauthPartner implements PreauthGateway {

    static final String SCHEME = "nhcx";
    static final String PARTNER = "nhcx";

    private final RegionRules regions;
    private final SecretResolver secrets;
    private final ObjectMapper json;
    private final RestClient http;
    private final String baseUrl;
    private final String submitPath;

    @Autowired
    HttpPreauthPartner(RegionRules regions, SecretResolver secrets, ObjectMapper json, ResilientHttpClient integration,
                       @Value("${app.insurance.preauth.base-url:}") String baseUrl, @Value("${app.insurance.preauth.submit-path:/preauth}") String submitPath) {
        this.regions = regions;
        this.secrets = secrets;
        this.json = json;
        this.http = integration.builder("preauth-partner").build();
        this.baseUrl = baseUrl;
        this.submitPath = submitPath;
    }

    @Override
    public String scheme() {
        return SCHEME;
    }

    @Override
    public String partner() {
        return PARTNER;
    }

    /** The region whose preauth_scheme this adapter speaks (read from the regions table, never named here). */
    @Override
    public String jurisdiction() {
        return regions.all().stream().filter(r -> SCHEME.equals(r.preauthScheme())).map(RegionRules.Region::code).findFirst().orElse("");
    }

    @Override
    public String payerIdentifierKey() {
        return "irdai";
    }

    @Override
    public Optional<byte[]> webhookSecret() {
        return secrets.platform("insurance-preauth-webhook-secret").filter(s -> !s.isBlank()).map(s -> s.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public Submitted submit(Submission s) {
        String path = s.parentRef() == null ? submitPath : submitPath + "/" + enc(s.parentRef()) + "/enhancements";
        JsonNode r = post(path, s.claim(), s.requestId());
        String ref = r == null ? null : text(r, "reference") != null ? text(r, "reference") : text(r, "id");
        if (ref == null) throw new IllegalStateException("partner answer without a reference");
        return new Submitted(ref);
    }

    @Override
    public void respond(String externalRef, String communication) {
        post(submitPath + "/" + enc(externalRef) + "/communications", communication, null);
    }

    @Override
    public Optional<Decision> status(String externalRef) {
        configured();
        try {
            byte[] body = http.get().uri(baseUrl + submitPath + "/" + enc(externalRef)).header("Authorization", "Bearer " + key()).retrieve().body(byte[].class);
            return body == null || body.length == 0 ? Optional.empty() : Optional.of(parse(body));
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404 || e.getStatusCode().value() == 204) return Optional.empty();
            throw new IllegalStateException("partner unavailable");
        } catch (IllegalArgumentException e) {
            return Optional.empty(); // a status that is not a decision yet (still queued at the partner)
        }
    }

    @Override
    public Decision parse(byte[] body) {
        return PreauthClaimFhir.decision(json, body);
    }

    private JsonNode post(String path, String body, String idempotencyKey) {
        configured();
        try {
            RestClient.RequestBodySpec spec = http.post().uri(baseUrl + path).contentType(MediaType.parseMediaType("application/fhir+json"))
                    .header("Authorization", "Bearer " + key());
            if (idempotencyKey != null) spec = spec.header("Idempotency-Key", idempotencyKey);
            byte[] answer = spec.body(body).retrieve().body(byte[].class);
            return answer == null || answer.length == 0 ? null : json.readTree(answer);
        } catch (RestClientResponseException e) {
            int s = e.getStatusCode().value();
            if (s >= 400 && s < 500 && s != 401 && s != 408 && s != 429) throw new Refused("partner status " + s);
            throw new IllegalStateException("partner unavailable (" + s + ")");
        }
    }

    private void configured() {
        if (baseUrl.isBlank()) throw new IllegalStateException("preauth partner not configured");
    }

    private String key() {
        return secrets.platform("insurance-preauth-key").orElseThrow(() -> new IllegalStateException("preauth partner key missing"));
    }

    private static String enc(String v) {
        return java.net.URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isString() && !v.asString().isBlank() ? v.asString() : null;
    }
}

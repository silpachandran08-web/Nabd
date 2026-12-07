package com.nabd.hms.queue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ACC-038: the provider side of the Patient Access Edge's consumer contract (api/contracts/patient-access-edge__core.pact.json, Pact file
 * format). Every interaction the Edge's CoreClient relies on is replayed against the running Core with an Edge service token: the status
 * must match and every key the Edge reads must be present with the same JSON type. The Edge verifies its side in Acc038CoreContractTest.
 */
class Acc038PactProviderTest extends ApiTestBase {

    static final Path PACT = Path.of("../api/contracts/patient-access-edge__core.pact.json");
    static final ObjectMapper JSON = new ObjectMapper();

    @Autowired JwtEncoder encoder;
    @Autowired ClinicClock clinicClock;

    private static String sha256(String phone) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(phone.replaceAll("\\D", "").getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void everyEdgeInteractionHoldsAgainstCore() throws Exception {
        JsonNode pact = JSON.readTree(Files.readString(PACT));
        SeededTenant t = seedTenant();
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "pact@a.com", "+919512345678", false);
        String staff = loginAndGetAccessToken(doctor);
        String phone = "+919812345678";
        assertThat(exchange("/v1/patients", HttpMethod.POST, authedJsonBody(staff, Map.of("name", "Asha Rao", "phone", phone, "dob", "1988-02-03", "gender", "female")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String edge = InternalTestTokens.mint(encoder, "patient-access-edge", t.id());
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (JsonNode i : pact.path("interactions")) {
            String state = i.path("providerStates").get(0).path("name").asString();
            String hash = "no patient on the phone".equals(state) ? sha256("+919000000000") : sha256(phone);
            JsonNode req = i.path("request");
            String path = req.path("path").asString().replace("{tid}", t.id().toString()).replace("{phoneHash}", hash);
            HttpHeaders h = new HttpHeaders();
            h.setBearerAuth(edge);
            h.setContentType(MediaType.APPLICATION_JSON);
            h.add("Idempotency-Key", UUID.randomUUID().toString());
            String body = req.has("body") ? req.path("body").toString()
                    .replace("{{dob.minor}}", clinicClock.today(t.id()).minusYears(6).toString()).replace("{{dob.adult}}", clinicClock.today(t.id()).minusYears(30).toString()) : null;
            ResponseEntity<String> r = http.exchange(url(path), HttpMethod.valueOf(req.path("method").asString()), new HttpEntity<>(body, h), String.class);
            String where = i.path("description").asString();
            if (r.getStatusCode().value() != i.path("response").path("status").asInt()) {
                failures.add(where + ": status " + r.getStatusCode().value() + " instead of " + i.path("response").path("status").asInt());
                continue;
            }
            shape(where, i.path("response").path("body"), JSON.readTree(r.getBody() == null || r.getBody().isBlank() ? "{}" : r.getBody()), failures);
            checked++;
        }
        assertThat(failures).as("Core broke what the Edge relies on").isEmpty();
        assertThat(checked).isEqualTo(pact.path("interactions").size());
    }

    /** Every key of expected is in actual with the same JSON type; the first element of a non-empty expected array is checked against the first of actual. */
    private static void shape(String where, JsonNode expected, JsonNode actual, List<String> failures) {
        if (expected.isObject()) {
            if (!actual.isObject()) {
                failures.add(where + ": expected an object, got " + actual.getNodeType());
                return;
            }
            expected.propertyNames().forEach(k -> {
                if (!actual.has(k)) {
                    failures.add(where + ": key " + k + " is missing");
                } else {
                    shape(where + "." + k, expected.get(k), actual.get(k), failures);
                }
            });
        } else if (expected.isArray()) {
            if (!actual.isArray()) {
                failures.add(where + ": expected an array, got " + actual.getNodeType());
            } else if (expected.size() > 0 && actual.size() > 0) {
                shape(where + "[0]", expected.get(0), actual.get(0), failures);
            } else if (expected.size() > 0) {
                failures.add(where + ": expected at least one element");
            }
        } else if (expected.getNodeType() != actual.getNodeType() && !(expected.isNumber() && actual.isNumber())) {
            failures.add(where + ": type " + actual.getNodeType() + " instead of " + expected.getNodeType());
        }
    }
}

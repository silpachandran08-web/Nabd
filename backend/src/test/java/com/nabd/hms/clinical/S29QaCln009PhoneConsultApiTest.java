package com.nabd.hms.clinical;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** QA t1 for CLN-009: the Rx sign gate stays server-side whatever the phone UI shows. Synthetic drugs and allergies only. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S29QaCln009PhoneConsultApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 800_000) + 100_000);

    private record Clinic(SeededTenant t, SeededStaff doc, String token, String patientId, String entry, String url) {
    }

    private String phone() {
        return "+9195" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff doc = ClinicianFixture.licensed(seedStaff(t, seedFullAccessRole(t.id()), "q" + SEQ.incrementAndGet() + "@c09.test", phone(), false));
        String token = loginAndGetAccessToken(doc);
        String pid = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "C09 Qa", "phone", phone(),
                "dob", "1985-05-05", "gender", "male")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", pid, "doctorId", doc.id().toString())), Map.class).getBody().get("id");
        return new Clinic(t, doc, token, pid, entry, "/v1/clinical/prescriptions/" + entry);
    }

    private ResponseEntity<Map> patch(Clinic c, Object items) {
        return exchange(c.url(), HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", items)), Map.class);
    }

    private ResponseEntity<Map> sign(Clinic c) {
        return exchange(c.url() + "/sign", HttpMethod.POST, authed(c.token()), Map.class);
    }

    private void allergy(Clinic c) {
        exchange("/v1/clinical/patients/" + c.patientId() + "/allergies", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("substance", "Penicillin", "severity", "severe", "reaction", "anaphylaxis")), Map.class);
    }

    private static Map<String, Object> pen(Object... overrides) {
        Map<String, Object> m = new java.util.HashMap<>(Map.of("drugName", "Amoxicillin-Penicillin combo", "dosage", "250mg"));
        if (overrides.length > 0) m.put("overrides", List.of(overrides));
        return m;
    }

    // P01 two warnings, one resolved
    @Test
    void p01_resolvingOneOfTwoWarningsStillBlocksSigning() {
        Clinic c = clinic();
        allergy(c);
        Map<String, Object> second = new java.util.HashMap<>(pen());
        second.put("dosage", "500mg");
        ResponseEntity<Map> saved = patch(c, List.of(pen(), second));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) saved.getBody().get("unresolvedWarnings")).intValue()).isEqualTo(2);
        Map<String, Object> first = pen(Map.of("kind", "allergy", "reasonCode", "direct_supervision"));
        ResponseEntity<Map> half = patch(c, List.of(first, second));
        assertThat(half.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sign(c).getStatusCode()).as("the second allergy warning is still open").isEqualTo(HttpStatus.CONFLICT);
    }

    // P02 reason code of another kind
    @Test
    void p02_aReasonCodeFromAnotherWarningKindIsRefused() {
        Clinic c = clinic();
        allergy(c);
        assertThat(patch(c, List.of(pen())).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = patch(c, List.of(pen(Map.of("kind", "allergy", "reasonCode", "benefit_outweighs_risk"))));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sign(c).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // P03 P04 signed Rx is final and an empty Rx is not signable
    @Test
    void p03_p04_signedRxIsImmutableAndAnEmptyRxCannotBeSigned() {
        Clinic c = clinic();
        assertThat(sign(c).getStatusCode()).as("nothing prescribed").isNotEqualTo(HttpStatus.OK);
        assertThat(patch(c, List.of(Map.of("drugName", "Cetirizine", "dosage", "10mg", "frequency", "1-0-1", "duration", "5 days"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sign(c).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> after = patch(c, List.of(Map.of("drugName", "Other drug", "dosage", "5mg")));
        assertThat(after.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // P05 unlicensed signer
    @Test
    void p05_aStaffMemberWhoIsNotALicensedClinicianCannotSign() {
        Clinic c = clinic();
        assertThat(patch(c, List.of(Map.of("drugName", "Cetirizine", "dosage", "10mg"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID role = seedRole(c.t().id(), "Nurse", false, new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("queue", true, true, true, false, false, false, false));
        String nurse = loginAndGetAccessToken(seedStaff(c.t(), role, "n" + SEQ.incrementAndGet() + "@c09.test", phone(), false));
        ResponseEntity<Map> r = exchange(c.url() + "/sign", HttpMethod.POST, authed(nurse), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(exchange(c.url(), HttpMethod.GET, authed(c.token()), Map.class).getBody().get("signedAt")).isNull();
    }

    // P06 same key, different body
    @Test
    void p06_aReusedIdempotencyKeyWithADifferentBodyIsNotASilentReplay() {
        Clinic c = clinic();
        String key = UUID.randomUUID().toString();
        Map<String, Object> a = Map.of("items", List.of(Map.of("drugName", "Cetirizine", "dosage", "10mg")));
        Map<String, Object> b = Map.of("items", List.of(Map.of("drugName", "Cetirizine", "dosage", "20mg")));
        exchange(c.url(), HttpMethod.PATCH, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, a), Map.class);
        ResponseEntity<Map> second = exchange(c.url(), HttpMethod.PATCH, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, b), Map.class);
        String stored = (String) ((Map) ((List) exchange(c.url(), HttpMethod.GET, authed(c.token()), Map.class).getBody().get("items")).get(0)).get("dosage");
        boolean replayed = second.getHeaders().getFirst("Idempotent-Replayed") != null;
        // either the new body is applied, or the server says the key was reused (4xx); a 200 replay that drops the edit looks saved to the doctor but is not
        assertThat(replayed && second.getStatusCode().is2xxSuccessful()).as("200 replay of the OLD body for a different payload (stored dosage " + stored + ")").isFalse();
    }

    // P07 cross tenant
    @Test
    void p07_anotherClinicCannotEditOrSignThisPrescription() {
        Clinic a = clinic();
        Clinic b = clinic();
        assertThat(patch(a, List.of(Map.of("drugName", "Cetirizine", "dosage", "10mg"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> edit = exchange(a.url(), HttpMethod.PATCH, authedJsonBody(b.token(), Map.of("items", List.of(Map.of("drugName", "X", "dosage", "1mg")))), Map.class);
        assertThat(edit.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(exchange(a.url() + "/sign", HttpMethod.POST, authed(b.token()), Map.class).getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(exchange(a.url(), HttpMethod.GET, authed(b.token()), Map.class).getStatusCode().is2xxSuccessful()
                && ((List) exchange(a.url(), HttpMethod.GET, authed(b.token()), Map.class).getBody().get("items")).size() > 0).isFalse();
    }
}

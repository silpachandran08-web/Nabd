package com.nabd.hms.specialty;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** QA t1 for CLN-044: schema bounds, amendment authority, no-grant absence, cross-tenant reads, no invented clinical content in starter templates. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S29QaCln044SpecialtyApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 700_000);

    private record Clinic(SeededTenant t, String ownerToken, SeededStaff doctor, String doctorToken, String patientId, String visitId) {
    }

    private String phone() {
        return "+9194" + (10000000 + SEQ.incrementAndGet());
    }

    private SeededStaff doctor(SeededTenant t, String ownerToken, String profile) {
        UUID role = seedRole(t.id(), "Doctor" + SEQ.incrementAndGet(), false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff d = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@q44.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true, professional_registration_no = 'KMC 55502' WHERE id = ?", d.id()));
        assertThat(exchange("/v1/staff/" + d.id() + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(ownerToken, Map.of("primary", profile)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return d;
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@q44.test", phone(), false);
        String ownerToken = loginAndGetAccessToken(owner);
        SeededStaff d = doctor(t, ownerToken, "DERM");
        String pid = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "name", "Q44 Patient", "phone", phone(), "dob", "1992-02-02", "gender", "female")), Map.class).getBody().get("id");
        String visit = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "patientId", pid, "doctorId", d.id().toString())), Map.class).getBody().get("id");
        return new Clinic(t, ownerToken, d, loginAndGetAccessToken(d), pid, visit);
    }

    private ResponseEntity<Map> put(String token, String visit, String set, Object body) {
        return exchange("/v1/specialty/visits/" + visit + "/observations/" + set, HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private Map<String, Object> obs(int version, Map<String, Object> values, String reason) {
        Map<String, Object> b = new HashMap<>(Map.of("version", version, "values", values));
        if (reason != null) b.put("amendmentReason", reason);
        return b;
    }

    // S01 + S02
    @Test
    void s01_s02_unknownSetAndMalformedValuesAreRefusedWithout500() {
        Clinic c = clinic();
        assertThat(put(c.doctorToken(), c.visitId(), "no_such_set", obs(1, Map.of("a", "b"), null)).getStatusCode().is4xxClientError()).isTrue();
        assertThat(put(c.doctorToken(), c.visitId(), "derm_visit", obs(1, Map.of("lesion_morphology", 5), null)).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(put(c.doctorToken(), c.visitId(), "derm_visit", obs(1, Map.of("distribution", "x".repeat(10_000)), null)).getStatusCode().is5xxServerError()).isFalse();
        assertThat(put(c.doctorToken(), c.visitId(), "derm_visit", obs(1, Map.of(), null)).getStatusCode().is5xxServerError()).isFalse();
        assertThat(put(c.doctorToken(), c.visitId(), "derm_visit", Map.of("version", 1)).getStatusCode().is5xxServerError()).isFalse();
        assertThat(put(c.doctorToken(), c.visitId(), "derm_visit", obs(0, Map.of("distribution", "face"), null)).getStatusCode().is5xxServerError()).isFalse();
    }

    // S03 + S04 amendment authority
    @Test
    void s03_s04_onlyTheVisitsDoctorOrAnApproverAmendsASignedNote_andAReasonIsRequired() {
        Clinic c = clinic();
        assertThat(put(c.doctorToken(), c.visitId(), "derm_visit", obs(1, Map.of("lesion_morphology", "papule"), null)).getStatusCode()).isEqualTo(HttpStatus.OK);
        exchange("/v1/clinical/notes/" + c.visitId(), HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("subjective", "itch")), Map.class);
        assertThat(exchange("/v1/clinical/notes/" + c.visitId() + "/sign", HttpMethod.POST, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> blank = put(c.doctorToken(), c.visitId(), "derm_visit", obs(1, Map.of("lesion_morphology", "plaque"), "   "));
        assertThat(blank.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        SeededStaff other = doctor(c.t(), c.ownerToken(), "DERM");
        ResponseEntity<Map> r = put(loginAndGetAccessToken(other), c.visitId(), "derm_visit", obs(1, Map.of("lesion_morphology", "plaque"), "Colleague correction"));
        assertThat(r.getStatusCode().is2xxSuccessful()).as("another doctor amended a signed note").isFalse();
        Map<String, Object> list = exchange("/v1/specialty/visits/" + c.visitId() + "/observations", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        assertThat(list.toString()).contains("papule").doesNotContain("plaque");
    }

    // S05 + S06
    @Test
    void s05_s06_otherTenantAndNoGrantSeeNothing() {
        Clinic a = clinic();
        Clinic b = clinic();
        put(a.doctorToken(), a.visitId(), "derm_visit", obs(1, Map.of("lesion_morphology", "papule"), null));
        ResponseEntity<Map> cross = exchange("/v1/specialty/visits/" + a.visitId() + "/observations", HttpMethod.GET, authed(b.doctorToken()), Map.class);
        assertThat(cross.getStatusCode().is2xxSuccessful() ? cross.getBody().toString() : "").doesNotContain("papule");
        ResponseEntity<Map> attrs = exchange("/v1/specialty/patients/" + a.patientId() + "/attributes", HttpMethod.GET, authed(b.doctorToken()), Map.class);
        assertThat(attrs.getStatusCode().is2xxSuccessful() ? attrs.getBody().toString() : "").doesNotContain("fitzpatrick=");

        UUID none = seedRole(a.t().id(), "Desk", false, new ModuleGrant("queue", true, true, true, false, false, false, false));
        String desk = loginAndGetAccessToken(seedStaff(a.t(), none, "k" + SEQ.incrementAndGet() + "@q44.test", phone(), false));
        ResponseEntity<Map> deskRead = exchange("/v1/specialty/visits/" + a.visitId() + "/observations", HttpMethod.GET, authed(desk), Map.class);
        // observations are filtered per module grant: 403 or an empty list are both safe, a value is a leak
        assertThat(deskRead.getStatusCode().is2xxSuccessful() ? deskRead.getBody().toString() : "").doesNotContain("papule");
        assertThat(exchange("/v1/specialty/field-sets/derm", HttpMethod.GET, authed(desk), Map.class).getStatusCode().is2xxSuccessful()).isFalse();
    }

    // S07 no invented clinical content in starter templates
    @Test
    void s07_starterTemplatesCarryNoDosesOrDrugNames() {
        String op = platformLoginAndGetAccessToken(seedOperator("sa-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
        String slug = "q44-" + SEQ.incrementAndGet();
        String jobId = (String) exchange("/v1/platform/provisioning-jobs", HttpMethod.POST, authedJsonBody(op, Map.of(
                "tenantSlug", slug, "tenantName", "Clinic " + slug, "region", "IN", "ownerEmail", "owner-" + slug + "@nabd.health",
                "ownerName", "Test Owner", "ownerMobile", "+9198764" + String.format("%05d", SEQ.incrementAndGet() % 100000),
                "brandName", "Brand " + slug, "path", "self_serve")), Map.class).getBody().get("id");
        Map<String, Object> body = null;
        for (int i = 0; i < 6; i++) {
            body = exchange("/v1/platform/provisioning-jobs/" + jobId + "/advance", HttpMethod.POST, authed(op), Map.class).getBody();
        }
        UUID tenantId = UUID.fromString((String) body.get("createdTenantId"));
        List<String> rows = inTenantTx(tenantId, () -> jdbc.queryForList(
                "SELECT t::text FROM note_templates t WHERE tenant_id = ? AND tags @> '[\"starter\"]'::jsonb", String.class, tenantId));
        assertThat(rows).isNotEmpty();
        for (String r : rows) {
            assertThat(r).doesNotContainPattern("(?i)\\b\\d+(\\.\\d+)?\\s?(mg|mcg|ml|iu|units?)\\b");
            assertThat(r).doesNotContainPattern("(?i)\\b(amoxicillin|paracetamol|ibuprofen|azithromycin|cetirizine|metformin|prednisolone)\\b");
        }
    }
}

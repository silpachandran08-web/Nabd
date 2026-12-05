package com.nabd.hms.specialty;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** W10 QA-B (independent) CLN-054: audiogram boundaries and malformed input, permission absence, media input abuse, cross-tenant. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W10QaBEntApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 800_000);
    private static final int[] HZ = {250, 500, 1000, 2000, 3000, 4000, 6000, 8000};

    private record Clinic(SeededTenant t, String ownerToken, String doctorToken, String visitId) {
    }

    private String phone() {
        return "+9193" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@qb54.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false), new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@qb54.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(ownerToken, Map.of("primary", "ENT")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("name", "QB Patient", "phone", phone(), "dob", "1985-01-01", "gender", "male")), Map.class).getBody().get("id");
        String visitId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getBody().get("id");
        return new Clinic(t, ownerToken, loginAndGetAccessToken(doctor), visitId);
    }

    private ResponseEntity<Map> put(String token, String visit, Object body) {
        return exchange("/v1/specialty/ent/visits/" + visit + "/audiogram", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private static Map<String, Object> cell(Object ear, Object cond, Object hz, Object db) {
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("ear", ear); m.put("conduction", cond); m.put("hz", hz); m.put("db", db); m.put("masked", false);
        return m;
    }

    @Test
    void e1_to_e5_audiogramBoundariesAndAbsence() {
        Clinic c = clinic();
        ResponseEntity<Map> none = exchange("/v1/specialty/ent/visits/" + c.visitId() + "/audiogram", HttpMethod.GET, authed(c.doctorToken()), Map.class);
        assertThat(none.getStatusCode().value()).as("E5 empty").isIn(200, 404);
        assertThat(put(c.doctorToken(), c.visitId(), Map.of("thresholds", List.of())).getStatusCode().value()).as("E1 empty list").isNotEqualTo(500);

        List<Map<String, Object>> all = new ArrayList<>();
        for (String ear : new String[]{"left", "right"}) for (String cond : new String[]{"air", "bone"}) for (int hz : HZ) all.add(cell(ear, cond, hz, hz % 130 - 10 < 120 ? 120 : 0));
        assertThat(put(c.doctorToken(), c.visitId(), Map.of("thresholds", all)).getStatusCode()).as("E1 32 cells at 120 dB").isEqualTo(HttpStatus.OK);
        assertThat(((List) exchange("/v1/specialty/ent/visits/" + c.visitId() + "/audiogram", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("thresholds"))).hasSize(32);
        assertThat(put(c.doctorToken(), c.visitId(), Map.of("thresholds", List.of(cell("left", "air", 500, -10)))).getStatusCode()).as("E3 shrink").isEqualTo(HttpStatus.OK);
        assertThat(((List) exchange("/v1/specialty/ent/visits/" + c.visitId() + "/audiogram", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("thresholds"))).as("replaced not merged").hasSize(1);

        List<Object[]> bad = List.of(new Object[]{"both", "air", 500, 10}, new Object[]{"left", "xray", 500, 10},
                new Object[]{"left", "air", null, 10}, new Object[]{null, "air", 500, 10}, new Object[]{"left", "air", "500", "ten"}, new Object[]{"left", "air", 500, 10.5});
        for (Object[] b : bad) {
            int code = put(c.doctorToken(), c.visitId(), Map.of("thresholds", List.of(cell(b[0], b[1], b[2], b[3])))).getStatusCode().value();
            if (code != 400 && code != 422) System.out.println("W10QAB E2 status " + code + " for " + java.util.Arrays.toString(b));
            assertThat(code).as("E2 " + java.util.Arrays.toString(b)).isIn(400, 422);
        }
        assertThat(put(c.doctorToken(), c.visitId(), Map.of()).getStatusCode().value()).as("E2 no thresholds key").isIn(400, 422);
        assertThat(put(c.doctorToken(), c.visitId(), Map.of("thresholds", "x")).getStatusCode().value()).isIn(400, 422);

        for (String url : new String[]{"/v1/specialty/ent/visits/" + c.visitId() + "/audiogram", "/v1/specialty/ent/pending-consents", "/v1/specialty/visits/" + c.visitId() + "/media"}) {
            // the shared visit-media list is clinical:view (any clinician sees it, like the consult), not ENT-only
            if (!url.endsWith("/media")) assertThat(exchange(url, HttpMethod.GET, authed(c.ownerToken()), Map.class).getStatusCode().value()).as("E4 owner without ENT: " + url).isIn(403, 404);
            assertThat(exchange(url, HttpMethod.GET, new org.springframework.http.HttpEntity<>(new HttpHeaders()), Map.class).getStatusCode()).as("E4 anon " + url).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    /** T-BUG: a threshold sent without db must be rejected; the DTO's primitive int stores it as 0 dB HL (normal hearing). */
    @Test
    void e2b_missingDbIsRejectedNotStoredAsZero() {
        Clinic c = clinic();
        ResponseEntity<Map> r = put(c.doctorToken(), c.visitId(), Map.of("thresholds", List.of(cell("left", "air", 500, null))));
        assertThat(r.getStatusCode().value()).as("missing db accepted and stored as 0 dB: " + exchange("/v1/specialty/ent/visits/" + c.visitId() + "/audiogram",
                HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody()).isIn(400, 422);
    }

    @Test
    void e6_e7_mediaAbuseAndCrossTenant() {
        Clinic a = clinic();
        Clinic b = clinic();
        String url = "/v1/specialty/visits/" + a.visitId() + "/media";
        for (Map<String, Object> body : List.of(Map.<String, Object>of("uploadId", UUID.randomUUID().toString(), "kind", "other"),
                Map.<String, Object>of("uploadId", "not-a-uuid", "kind", "other"), Map.<String, Object>of("uploadId", UUID.randomUUID().toString(), "kind", "hologram"),
                Map.<String, Object>of("kind", "other"))) {
            assertThat(exchange(url, HttpMethod.POST, authedJsonBody(a.doctorToken(), body), Map.class).getStatusCode().value()).as(body.toString()).isIn(400, 404, 422);
        }
        assertThat(exchange("/v1/specialty/visits/not-a-uuid/media", HttpMethod.GET, authed(a.doctorToken()), Map.class).getStatusCode().value()).isIn(400, 404);
        assertThat(exchange("/v1/specialty/ent/visits/" + b.visitId() + "/audiogram", HttpMethod.GET, authed(a.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(put(a.doctorToken(), b.visitId(), Map.of("thresholds", List.of(cell("left", "air", 500, 10)))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // pending-consents of A never shows B's orders
        List<Map<String, Object>> pa = (List<Map<String, Object>>) exchange("/v1/specialty/ent/pending-consents", HttpMethod.GET, authed(a.doctorToken()), Map.class).getBody().get("items");
        assertThat(pa).isEmpty();
    }
}

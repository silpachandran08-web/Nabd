package com.nabd.hms.specialty;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 12 QA-B on CLN-055: independent of Cln055OrthApiTest. Grants, non-xray, bad ranges, repeated casts on one visit, replay, PHI in audit/event. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W12QbOrthApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);

    private record Clinic(SeededTenant t, String ownerToken, String doctorToken, String nonClinicianToken, String entToken, String patientId, String visitId) { }

    private String phone() {
        return "+9193" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@qb55.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false), new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@qb55.test", phone(), false);
        SeededStaff nonClin = seedStaff(t, role, "n" + SEQ.incrementAndGet() + "@qb55.test", phone(), false);
        SeededStaff ent = seedStaff(t, role, "e" + SEQ.incrementAndGet() + "@qb55.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id IN (?, ?, ?)", doctor.id(), ent.id(), nonClin.id()));
        String ownerToken = loginAndGetAccessToken(owner);
        for (var e : Map.of(doctor.id(), "ORTH", nonClin.id(), "ORTH", ent.id(), "ENT").entrySet()) {
            assertThat(exchange("/v1/staff/" + e.getKey() + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(ownerToken, Map.of("primary", e.getValue())), Map.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = false WHERE id = ?", nonClin.id()));
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "name", "QB55 Patient", "phone", phone(), "dob", "1985-01-01", "gender", "male")), Map.class).getBody().get("id");
        String visitId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getBody().get("id");
        return new Clinic(t, ownerToken, loginAndGetAccessToken(doctor), loginAndGetAccessToken(nonClin), loginAndGetAccessToken(ent), patientId, visitId);
    }

    private String sql(Clinic c, String q) {
        return inTenantTx(c.t().id(), () -> String.valueOf(jdbc.queryForObject(q, Object.class)));
    }

    private ResponseEntity<Map> post(String url, String token, Object body) {
        return exchange(url, HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private static Map<String, Object> cast(String site, String side, LocalDate applied, LocalDate due) {
        return Map.of("site", site, "side", side, "kind", "cast", "appliedOn", applied.toString(), "removalDueOn", due.toString());
    }

    // C55-12 / C55-15
    @Test
    void ownerWithoutOrthGrantAndAnEntDoctorAreRefusedOnEveryEndpoint() {
        Clinic c = clinic();
        for (String token : List.of(c.ownerToken(), c.entToken())) {
            assertThat(exchange("/v1/specialty/orth/pending-xrays", HttpMethod.GET, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange("/v1/specialty/orth/cast-removals", HttpMethod.GET, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(post("/v1/specialty/orth/visits/" + c.visitId() + "/immobilisations", token, cast("Wrist", "left", LocalDate.now(), LocalDate.now().plusDays(10))).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(post("/v1/specialty/orth/immobilisations/" + UUID.randomUUID() + "/removal", token, Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(post("/v1/specialty/visits/media/" + UUID.randomUUID() + "/review", token, Map.of("finding", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(exchange("/v1/specialty/orth/pending-xrays", HttpMethod.GET, authed("junk"), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // C55-02 / C55-03 / C55-04 / C55-05 / C55-13
    @Test
    void reviewRules_nonClinician_nonXray_badBody_replay_andNoPhiInTheAudit() throws Exception {
        Clinic c = clinic();
        String xray = media(c, "xray");
        String us = media(c, "ultrasound");
        String url = "/v1/specialty/visits/media/" + xray + "/review";

        assertThat(post(url, c.nonClinicianToken(), Map.of("finding", "ok")).getStatusCode()).as("ORTH profile but not a clinician").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post("/v1/specialty/visits/media/" + us + "/review", c.doctorToken(), Map.of("finding", "ok")).getStatusCode().value()).isEqualTo(422);
        assertThat(post(url, c.doctorToken(), Map.of("finding", "x".repeat(501))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(url, c.doctorToken(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post("/v1/specialty/visits/media/" + UUID.randomUUID() + "/review", c.doctorToken(), Map.of("finding", "ok")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post("/v1/specialty/visits/media/not-a-uuid/review", c.doctorToken(), Map.of("finding", "ok")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sql(c, "SELECT count(*) FROM visit_media WHERE reviewed_at IS NOT NULL")).isEqualTo("0");

        // the same Idempotency-Key replays the stored answer, no second audit row, no 409
        var first = authedJsonBody(c.doctorToken(), Map.of("finding", "Secret finding text FINDING-MARK"));
        HttpHeaders h = new HttpHeaders();
        h.putAll(first.getHeaders());
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        var keyed = new HttpEntity<>(first.getBody(), h);
        ResponseEntity<Map> a = exchange(url, HttpMethod.POST, keyed, Map.class);
        ResponseEntity<Map> b = exchange(url, HttpMethod.POST, keyed, Map.class);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(b.getStatusCode()).as("replay with the same key").isEqualTo(HttpStatus.OK);
        assertThat(sql(c, "SELECT count(*) FROM audit_log WHERE action = 'visit_media.reviewed'")).isEqualTo("1");
        assertThat(sql(c, "SELECT after::text FROM audit_log WHERE action = 'visit_media.reviewed'")).doesNotContain("FINDING-MARK").doesNotContain("QB55");
    }

    // C55-07 / C55-08 / C55-09 / C55-10 / C55-11 / C55-14
    @Test
    void twoCastsOnOneVisit_boundaries_badDatesAndRanges_removalTwice_eventHasNoPhi() {
        Clinic c = clinic();
        LocalDate today = LocalDate.now();
        String url = "/v1/specialty/orth/visits/" + c.visitId() + "/immobilisations";

        ResponseEntity<Map> left = post(url, c.doctorToken(), cast("Distal radius", "left", today, today.plusDays(42)));
        ResponseEntity<Map> right = post(url, c.doctorToken(), cast("Tibia", "right", today, today.plusDays(30)));
        assertThat(left.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(right.getStatusCode()).as("second cast on the same visit by the visit doctor: " + right.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(post(url, c.doctorToken(), cast("Same day", "both", today, today)).getStatusCode()).as("0-day boundary").isEqualTo(HttpStatus.CREATED);
        assertThat(post(url, c.doctorToken(), cast("Far", "left", today, today.plusDays(731))).getStatusCode()).as("731 days: list only, no recall").isEqualTo(HttpStatus.CREATED);

        var items = (List<Map>) exchange("/v1/specialty/orth/cast-removals?from=" + today + "&to=" + today.plusDays(60), HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items");
        assertThat(items).hasSize(3);

        assertThat(post(url, c.doctorToken(), cast("Bad", "left", today, today.minusDays(1))).getStatusCode().value()).isEqualTo(422);
        assertThat(post(url, c.doctorToken(), Map.of("site", "x", "side", "left", "kind", "cast", "appliedOn", today.toString())).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(url, c.doctorToken(), Map.of("site", " ", "side", "left", "kind", "cast", "appliedOn", today.toString(), "removalDueOn", today.toString())).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(url, c.doctorToken(), Map.of("site", "x", "side", "left", "kind", "cast", "appliedOn", "31-02-2026", "removalDueOn", "2026-12-01")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post("/v1/specialty/orth/visits/" + UUID.randomUUID() + "/immobilisations", c.doctorToken(), cast("x", "left", today, today)).getStatusCode().is4xxClientError()).isTrue();

        String base = "/v1/specialty/orth/cast-removals";
        assertThat(exchange(base + "?from=" + today.plusDays(5) + "&to=" + today, HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode().value()).isEqualTo(422);
        assertThat(exchange(base + "?from=" + today + "&to=" + today.plusDays(367), HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode().value()).isEqualTo(422);
        assertThat(exchange(base + "?from=" + today + "&to=" + today.plusDays(366), HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).as("366-day boundary").isEqualTo(HttpStatus.OK);
        assertThat(exchange(base + "?from=yesterday", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        String id = (String) left.getBody().get("id");
        assertThat(post("/v1/specialty/orth/immobilisations/" + id + "/removal", c.doctorToken(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post("/v1/specialty/orth/immobilisations/" + id + "/removal", c.doctorToken(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(post("/v1/specialty/orth/immobilisations/not-a-uuid/removal", c.doctorToken(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        var after = (List<Map>) exchange("/v1/specialty/orth/cast-removals?from=" + today + "&to=" + today.plusDays(60), HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items");
        assertThat(after).extracting(m -> m.get("id")).doesNotContain(id);

        String payload = sql(c, "SELECT payload::text FROM outbox_events WHERE event_type = 'specialty.cast_removal.due.v1' AND aggregate_id = '" + id + "'");
        assertThat(payload).contains("patientRef").doesNotContain("QB55").doesNotContain("+9193");
        assertThat(sql(c, "SELECT count(*) FROM audit_log WHERE action = 'immobilisation.recorded' AND after::text LIKE '%QB55%'")).isEqualTo("0");
    }

    // C55-06
    @Test
    void anotherClinicCannotReadOrRemoveOrSignOff() throws Exception {
        Clinic a = clinic(), b = clinic();
        String id = (String) post("/v1/specialty/orth/visits/" + a.visitId() + "/immobilisations", a.doctorToken(), cast("Wrist", "left", LocalDate.now(), LocalDate.now().plusDays(5))).getBody().get("id");
        String xray = media(a, "xray");
        assertThat(post("/v1/specialty/orth/visits/" + a.visitId() + "/immobilisations", b.doctorToken(), cast("Wrist", "left", LocalDate.now(), LocalDate.now().plusDays(5))).getStatusCode().is4xxClientError()).isTrue();
        assertThat(post("/v1/specialty/orth/immobilisations/" + id + "/removal", b.doctorToken(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post("/v1/specialty/visits/media/" + xray + "/review", b.doctorToken(), Map.of("finding", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((List) exchange("/v1/specialty/orth/pending-xrays", HttpMethod.GET, authed(b.doctorToken()), Map.class).getBody().get("items")).isEmpty();
        assertThat(sql(a, "SELECT count(*) FROM visit_media WHERE reviewed_at IS NOT NULL")).isEqualTo("0");
    }

    // ---- upload helpers ----
    private String media(Clinic c, String kind) throws Exception {
        byte[] data = png();
        Map<String, Object> s = exchange("/v1/files/uploads", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of(
                "purpose", "clinical_photo", "contentType", "image/png", "sizeBytes", data.length)), Map.class).getBody();
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        assertThat(http.exchange(URI.create(url((String) s.get("putUrl"))), HttpMethod.PUT, new HttpEntity<>(data, h), Void.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String id = (String) s.get("uploadId");
        assertThat(exchange("/v1/files/uploads/" + id + "/complete", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        for (int i = 0; i < 300; i++) {
            String st = (String) exchange("/v1/files/" + id, HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("status");
            if (!"pending_scan".equals(st)) break;
            Thread.sleep(100);
        }
        ResponseEntity<Map> m = exchange("/v1/specialty/visits/" + c.visitId() + "/media", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("uploadId", id, "kind", kind)), Map.class);
        assertThat(m.getStatusCode().is2xxSuccessful()).as(String.valueOf(m.getBody())).isTrue();
        return (String) m.getBody().get("mediaId");
    }

    private static byte[] png() throws IOException {
        BufferedImage img = new BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 24; y++) for (int x = 0; x < 32; x++) img.setRGB(x, y, (x * 8) << 16 | (y * 10) << 8 | (SEQ.incrementAndGet() % 200));
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        ImageIO.write(img, "png", b);
        return b.toByteArray();
    }
}

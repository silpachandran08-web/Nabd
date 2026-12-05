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

/**
 * CLN-055: X-ray pending list and one-time sign-off (409 ALREADY_REVIEWED, audit, non-clinician and non-ortho callers refused, other tenant sees
 * nothing), immobilisations with the cast-removal-due list, the recall and the event, removal, and date validation. Physio blocks reuse the CLN-048
 * session API and are not re-tested here.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln055OrthApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 600_000);

    private record Clinic(SeededTenant t, String ownerToken, String doctorToken, String patientId, String visitId) {
    }

    private String phone() {
        return "+9194" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c55.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@c55.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT,
                authedJsonBody(ownerToken, Map.of("primary", "ORTH")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "name", "C55 Patient", "phone", phone(), "dob", "1985-01-01", "gender", "male")), Map.class).getBody().get("id");
        String visitId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getBody().get("id");
        return new Clinic(t, ownerToken, loginAndGetAccessToken(doctor), patientId, visitId);
    }

    private int count(Clinic c, String sql) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, Integer.class));
    }

    @Test
    void ac1_xrayStaysPending_untilSignedOff_once_audited_andOnlyByAnOrthoClinician() throws Exception {
        Clinic c = clinic();
        String up = upload(c.doctorToken(), png(40, 30));
        String mediaId = (String) exchange("/v1/specialty/visits/" + c.visitId() + "/media", HttpMethod.POST,
                authedJsonBody(c.doctorToken(), Map.of("uploadId", up, "kind", "xray")), Map.class).getBody().get("mediaId");

        List<Map<String, Object>> pending = (List<Map<String, Object>>) exchange("/v1/specialty/orth/pending-xrays", HttpMethod.GET, authed(c.doctorToken()), Map.class)
                .getBody().get("items");
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0)).containsEntry("mediaId", mediaId).containsEntry("patientName", "C55 Patient");

        String url = "/v1/specialty/visits/media/" + mediaId + "/review";
        assertThat(exchange(url, HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("finding", " ")), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(url, HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("finding", "ok")), Map.class).getStatusCode())
                .as("the owner holds no specialty_orth:edit").isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<Map> ok = exchange(url, HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("finding", "Undisplaced, alignment kept")), Map.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsKeys("reviewedBy", "reviewedAt");
        assertThat((List) exchange("/v1/specialty/orth/pending-xrays", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).isEmpty();
        assertThat(count(c, "SELECT count(*) FROM visit_media WHERE reviewed_at IS NOT NULL AND review_finding = 'Undisplaced, alignment kept'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'visit_media.reviewed'")).isEqualTo(1);

        ResponseEntity<Map> again = exchange(url, HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("finding", "Changed my mind")), Map.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody()).containsEntry("code", "ALREADY_REVIEWED");
        assertThat(count(c, "SELECT count(*) FROM visit_media WHERE review_finding = 'Undisplaced, alignment kept'")).as("the first sign-off stands").isEqualTo(1);

        // another clinic sees nothing and cannot sign this image off
        Clinic other = clinic();
        assertThat((List) exchange("/v1/specialty/orth/pending-xrays", HttpMethod.GET, authed(other.doctorToken()), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange("/v1/specialty/visits/media/" + mediaId + "/review", HttpMethod.POST, authedJsonBody(other.doctorToken(), Map.of("finding", "x")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void ac2_castOnTheDueList_withRecallAndEvent_removalClearsIt_badDatesAre422() {
        Clinic c = clinic();
        LocalDate applied = LocalDate.now();
        LocalDate due = applied.plusDays(42);
        Map<String, Object> body = Map.of("site", "Distal radius", "side", "left", "kind", "cast", "mechanism", "Fall on outstretched hand",
                "appliedOn", applied.toString(), "removalDueOn", due.toString());
        String url = "/v1/specialty/orth/visits/" + c.visitId() + "/immobilisations";
        ResponseEntity<Map> made = exchange(url, HttpMethod.POST, authedJsonBody(c.doctorToken(), body), Map.class);
        assertThat(made.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = (String) made.getBody().get("id");

        List<Map<String, Object>> due1 = (List<Map<String, Object>>) exchange("/v1/specialty/orth/cast-removals?from=" + due + "&to=" + due, HttpMethod.GET,
                authed(c.doctorToken()), Map.class).getBody().get("items");
        assertThat(due1).hasSize(1);
        assertThat(due1.get(0)).containsEntry("id", id).containsEntry("removalDueOn", due.toString()).containsEntry("side", "left");
        assertThat((List) exchange("/v1/specialty/orth/cast-removals?from=" + applied + "&to=" + applied.plusDays(10), HttpMethod.GET, authed(c.doctorToken()), Map.class)
                .getBody().get("items")).as("not due yet").isEmpty();

        assertThat(count(c, "SELECT count(*) FROM recall_orders WHERE reason_code = 'cast_removal' AND due_date = DATE '" + due + "'")).as("the recall").isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM outbox_events WHERE event_type = 'specialty.cast_removal.due.v1' AND aggregate_id = '" + id + "'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'immobilisation.recorded'")).isEqualTo(1);

        assertThat(exchange(url, HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("site", "Tibia", "side", "right", "kind", "cast",
                "appliedOn", applied.toString(), "removalDueOn", applied.minusDays(1).toString())), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(exchange(url, HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("site", "Tibia", "side", "up", "kind", "cast",
                "appliedOn", applied.toString(), "removalDueOn", due.toString())), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(url, HttpMethod.POST, authedJsonBody(c.ownerToken(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        Clinic other = clinic();
        assertThat((List) exchange("/v1/specialty/orth/cast-removals?from=" + due + "&to=" + due, HttpMethod.GET, authed(other.doctorToken()), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange("/v1/specialty/orth/immobilisations/" + id + "/removal", HttpMethod.POST, authedJsonBody(other.doctorToken(), Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(exchange("/v1/specialty/orth/immobilisations/" + id + "/removal", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat((List) exchange("/v1/specialty/orth/cast-removals?from=" + due + "&to=" + due, HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange("/v1/specialty/orth/immobilisations/" + id + "/removal", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    // ---- upload pipeline helpers (PLT-029), bytes are synthetic ----

    private static byte[] png(int w, int h) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, (x * 255 / w) << 16 | (y * 255 / h) << 8 | 120);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        ImageIO.write(img, "png", b);
        return b.toByteArray();
    }

    private String upload(String token, byte[] data) throws InterruptedException {
        Map<String, Object> s = exchange("/v1/files/uploads", HttpMethod.POST, authedJsonBody(token, Map.of(
                "purpose", "clinical_photo", "contentType", "image/png", "sizeBytes", data.length)), Map.class).getBody();
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        assertThat(http.exchange(URI.create(url((String) s.get("putUrl"))), HttpMethod.PUT, new HttpEntity<>(data, h), Void.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String id = (String) s.get("uploadId");
        assertThat(exchange("/v1/files/uploads/" + id + "/complete", HttpMethod.POST, authedJsonBody(token, Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        for (int i = 0; i < 300; i++) {
            String st = (String) exchange("/v1/files/" + id, HttpMethod.GET, authed(token), Map.class).getBody().get("status");
            if (!"pending_scan".equals(st)) {
                assertThat(st).isEqualTo("available");
                return id;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("scan never finished");
    }
}

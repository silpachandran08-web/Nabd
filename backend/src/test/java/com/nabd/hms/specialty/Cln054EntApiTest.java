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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-054: ENT audiogram grid (422 THRESHOLD_RANGE, replay, scope), visit media attach/list (scan gate, kind, other visit, other tenant),
 * ENT procedure template on the CLN-048 catalogue with the CLN-014 consent gate, and the pending-consents widget feed.
 * Video transcode and poster frames are not built, so no test covers them.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln054EntApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 300_000);
    private static final String SIG = "<svg viewBox=\"0 0 600 200\"><path d=\"M10 10 L40 30 L70 50 L100 50 L130 60 L160 70 L200 80\"/>"
            + "<path d=\"M300 20 L310 30 L320 40 L330 45\"/></svg>";

    private record Clinic(SeededTenant t, SeededStaff owner, String ownerToken, String doctorToken, String patientId, String visitId) {
    }

    private String phone() {
        return "+9193" + (10000000 + SEQ.incrementAndGet());
    }

    /** Owner (all modules) + an ENT doctor; one patient checked in; a SYRINGE charge exists. */
    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c54.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@c54.test", phone(), false);
        inTenantTx(t.id(), () -> {
            jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id());
            jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?,?,?,?,?,?)",
                    t.id(), "SYRINGE", "Ear syringing", "Procedure", 300, 0);
        });
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT,
                authedJsonBody(ownerToken, Map.of("primary", "ENT")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "name", "C54 Patient", "phone", phone(), "dob", "1985-01-01", "gender", "male")), Map.class).getBody().get("id");
        String visitId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getBody().get("id");
        return new Clinic(t, owner, ownerToken, loginAndGetAccessToken(doctor), patientId, visitId);
    }

    private static Map<String, Object> cell(String ear, String conduction, int hz, int db) {
        return Map.of("ear", ear, "conduction", conduction, "hz", hz, "db", db, "masked", false);
    }

    private ResponseEntity<Map> saveGrid(Clinic c, String visit, List<Map<String, Object>> cells) {
        return exchange("/v1/specialty/ent/visits/" + visit + "/audiogram", HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("thresholds", cells)), Map.class);
    }

    private int count(Clinic c, String sql) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, Integer.class));
    }

    @Test
    void ac_audiogram_savedAsGrid_rangeIs422_replayIsOneRecord_otherDoctorForbidden() {
        Clinic c = clinic();
        List<Map<String, Object>> grid = List.of(cell("right", "air", 1000, 20), cell("left", "air", 250, -10), cell("left", "bone", 500, 120),
                Map.of("ear", "right", "conduction", "bone", "hz", 2000, "db", 35, "masked", true));
        assertThat(saveGrid(c, c.visitId(), grid).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> got = exchange("/v1/specialty/ent/visits/" + c.visitId() + "/audiogram", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        List<Map<String, Object>> stored = (List<Map<String, Object>>) got.get("thresholds");
        assertThat(stored).hasSize(4);
        assertThat(stored.get(0)).containsEntry("ear", "left").containsEntry("conduction", "air").containsEntry("hz", 250).containsEntry("db", -10);
        assertThat(stored).anySatisfy(t -> assertThat(t).containsEntry("masked", true).containsEntry("hz", 2000));

        assertThat(saveGrid(c, c.visitId(), grid).getStatusCode()).isEqualTo(HttpStatus.OK); // replay
        assertThat(count(c, "SELECT count(*) FROM audiograms")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action LIKE 'ent_audiogram.%'")).isEqualTo(1);

        for (int db : new int[]{121, -11}) {
            ResponseEntity<Map> bad = saveGrid(c, c.visitId(), List.of(cell("left", "air", 500, db)));
            assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
            assertThat(bad.getBody()).containsEntry("code", "THRESHOLD_RANGE");
        }
        assertThat(saveGrid(c, c.visitId(), List.of(cell("left", "air", 500, 10), cell("left", "air", 500, 15))).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(saveGrid(c, c.visitId(), List.of(cell("left", "air", 777, 10))).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(count(c, "SELECT jsonb_array_length(thresholds) FROM audiograms")).as("rejected saves leave the stored grid alone").isEqualTo(4);

        // the owner has no ENT profile: no specialty_ent:edit
        assertThat(exchange("/v1/specialty/ent/visits/" + c.visitId() + "/audiogram", HttpMethod.PUT,
                authedJsonBody(c.ownerToken(), Map.of("thresholds", grid)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void ac_audiogram_otherTenantVisitIsNotFound() {
        Clinic a = clinic();
        Clinic b = clinic();
        assertThat(saveGrid(a, b.visitId(), List.of(cell("left", "air", 500, 10))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/specialty/visits/" + b.visitId() + "/media", HttpMethod.GET, authed(a.doctorToken()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void ac_media_attachListAndTheGates() throws Exception {
        Clinic c = clinic();
        String up = upload(c.doctorToken(), png(40, 30));
        ResponseEntity<Map> r = attach(c, c.visitId(), up, "endoscopy_image");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String mediaId = (String) r.getBody().get("mediaId");
        assertThat(attach(c, c.visitId(), up, "endoscopy_image").getBody().get("mediaId")).as("same upload again is the same media").isEqualTo(mediaId);
        assertThat(count(c, "SELECT count(*) FROM visit_media")).isEqualTo(1);

        List<Map<String, Object>> items = (List<Map<String, Object>>) exchange("/v1/specialty/visits/" + c.visitId() + "/media", HttpMethod.GET,
                authed(c.doctorToken()), Map.class).getBody().get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("kind", "endoscopy_image").containsEntry("id", mediaId);
        assertThat((String) items.get(0).get("url")).isNotBlank();

        assertThat(attach(c, c.visitId(), upload(c.doctorToken(), png(41, 30)), "endoscopy_video").getStatusCode()).as("an image is not a video")
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        // an upload already attached to one visit cannot be attached to another visit
        String otherVisit = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of(
                "patientId", c.patientId(), "doctorId", doctorOf(c))), Map.class).getBody().get("id");
        ResponseEntity<Map> reuse = attach(c, otherVisit, up, "endoscopy_image");
        assertThat(reuse.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(reuse.getBody()).containsEntry("code", "UPLOAD_NOT_CLEAN");
        // a scan that is still pending (file never uploaded) is not clean
        Map<String, Object> slot = exchange("/v1/files/uploads", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of(
                "purpose", "clinical_photo", "contentType", "image/png", "sizeBytes", 100)), Map.class).getBody();
        assertThat(attach(c, c.visitId(), (String) slot.get("uploadId"), "other").getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        // a clinician with clinical access but no specialty profile cannot attach
        UUID role = seedRole(c.t().id(), "Observer", false, new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff plain = seedStaff(c.t(), role, "p" + SEQ.incrementAndGet() + "@c54.test", phone(), false);
        assertThat(exchange("/v1/specialty/visits/" + c.visitId() + "/media", HttpMethod.POST, authedJsonBody(loginAndGetAccessToken(plain), Map.of(
                "uploadId", up, "kind", "other")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void ac_enTemplate_consentRequiredBeforeCompletion_andPendingConsentsWidget() {
        Clinic c = clinic();
        ResponseEntity<Map> saved = exchange("/v1/specialty/procedures", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of(
                "name", "Ear syringing", "chargeCode", "SYRINGE", "kind", "other", "profile", "ENT", "preCare", "pre", "postCare", "post")), Map.class);
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String procId = (String) saved.getBody().get("id");
        List<Map<String, Object>> cat = (List<Map<String, Object>>) exchange("/v1/specialty/procedures?profile=ENT", HttpMethod.GET, authed(c.doctorToken()),
                Map.class).getBody().get("items");
        assertThat(cat).hasSize(1);
        assertThat(cat.get(0)).containsEntry("name", "Ear syringing").containsEntry("preCare", "pre"); // the template's pre-fill source

        ResponseEntity<Map> o = exchange("/v1/nursing/procedure-orders", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of(
                "queueEntryId", c.visitId(), "chargeCode", "SYRINGE")), Map.class);
        assertThat(o.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) o.getBody().get("id");
        Map<String, Object> template = exchange("/v1/nursing/consent-templates", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of(
                "chargeCode", "SYRINGE", "lang", "en", "title", "Ear syringing consent", "bodyHtml", "<p>clinic wording</p>")), Map.class).getBody();

        List<Map<String, Object>> pending = pending(c);
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0)).containsEntry("orderId", orderId).containsEntry("queueEntryId", c.visitId()).containsEntry("chargeName", "Ear syringing");

        Map<String, Object> session = new HashMap<>(Map.of("queueEntryId", c.visitId(), "procedureId", procId, "settings", Map.of(), "reactionGrade", 0));
        ResponseEntity<Map> blocked = exchange("/v1/specialty/sessions", HttpMethod.POST, authedJsonBody(c.doctorToken(), session), Map.class);
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) blocked.getBody().get("type")).endsWith("CONSENT_REQUIRED");

        Map<String, Object> consent = Map.of("templateId", template.get("id"), "templateVersion", template.get("version"),
                "signer", Map.of("kind", "patient", "name", "C54 Patient"), "signatureSvg", SIG, "witnessStaffId", c.owner().id().toString(), "lang", "en");
        assertThat(exchange("/v1/nursing/procedure-orders/" + orderId + "/consent", HttpMethod.POST, authedJsonBody(c.ownerToken(), consent), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(pending(c)).as("signed consents leave the widget").isEmpty();
        assertThat(exchange("/v1/specialty/sessions", HttpMethod.POST, authedJsonBody(c.doctorToken(), session), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(exchange("/v1/specialty/ent/pending-consents", HttpMethod.GET, authed(c.ownerToken()), Map.class).getStatusCode())
                .as("the owner holds no specialty_ent:view").isEqualTo(HttpStatus.FORBIDDEN);
    }

    private List<Map<String, Object>> pending(Clinic c) {
        return (List<Map<String, Object>>) exchange("/v1/specialty/ent/pending-consents", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items");
    }

    private String doctorOf(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT doctor_id::text FROM queue_entries WHERE id = ?::uuid", String.class, c.visitId()));
    }

    private ResponseEntity<Map> attach(Clinic c, String visit, String uploadId, String kind) {
        return exchange("/v1/specialty/visits/" + visit + "/media", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("uploadId", uploadId, "kind", kind)), Map.class);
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

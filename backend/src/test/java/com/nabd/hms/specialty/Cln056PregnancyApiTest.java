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
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-056: start an episode (EDD, GA, ANC schedule, status sync, event), the scan EDD rule and the recorded choice, ANC overdue, ultrasound
 * pending until sign-off, closing with lactating / not_pregnant, and tenant isolation. Test clinics run on UTC, so "today" is the UTC date.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln056PregnancyApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 700_000);

    private record Clinic(SeededTenant t, String ownerToken, String doctorToken, String patientId, String visitId) {
    }

    private String phone() {
        return "+9194" + (10000000 + SEQ.incrementAndGet());
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c56.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@c56.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT,
                authedJsonBody(ownerToken, Map.of("primary", "GYN")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "name", "C56 Patient", "phone", phone(), "dob", "1992-01-01", "gender", "female")), Map.class).getBody().get("id");
        String visitId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getBody().get("id");
        return new Clinic(t, ownerToken, loginAndGetAccessToken(doctor), patientId, visitId);
    }

    private int count(Clinic c, String sql) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, Integer.class));
    }

    private ResponseEntity<Map> start(Clinic c, Map<String, Object> body) {
        return exchange("/v1/specialty/gyn/patients/" + c.patientId() + "/pregnancies", HttpMethod.POST, authedJsonBody(c.doctorToken(), body), Map.class);
    }

    private Map status(Clinic c) {
        return exchange("/v1/clinical/patients/" + c.patientId() + "/pregnancy-status", HttpMethod.GET, authed(c.ownerToken()), Map.class).getBody();
    }

    @Test
    void ac1_ac3_edd_ga_schedule_statusSync_event_audit_and_oneActiveEpisode() {
        Clinic c = clinic();
        LocalDate lmp = today().minusDays(70);
        ResponseEntity<Map> r = start(c, Map.of("lmp", lmp.toString(), "gravida", 2, "para", 1, "riskFlags", List.of("  advanced maternal age ", "advanced maternal age")));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map b = r.getBody();
        assertThat(b).containsEntry("edd", lmp.plusDays(280).toString()).containsEntry("eddLmp", lmp.plusDays(280).toString())
                .containsEntry("eddSource", "lmp").containsEntry("gaDays", 70).containsEntry("gaWeeks", 10).containsEntry("gaRemainderDays", 0);
        assertThat((List) b.get("riskFlags")).containsExactly("advanced maternal age");
        List<Map<String, Object>> items = (List<Map<String, Object>>) b.get("ancSchedule");
        assertThat(items).extracting(m -> m.get("code")).containsExactly("ANC1", "ANC2", "ANC3", "ANC4");
        assertThat(items.get(0)).containsEntry("dueFrom", lmp.toString()).containsEntry("dueTo", lmp.plusDays(84).toString()).containsEntry("status", "due");
        assertThat(items.get(3)).containsEntry("dueTo", lmp.plusDays(280).toString());

        Map st = status(c);
        assertThat(st).containsEntry("status", "pregnant").containsEntry("expectedDeliveryDate", lmp.plusDays(280).toString());
        assertThat(count(c, "SELECT count(*) FROM outbox_events WHERE event_type = 'specialty.pregnancy.started.v1' AND aggregate_id = '" + b.get("episodeId") + "'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'pregnancy_episode.started'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM patient_pregnancy_events")).isEqualTo(1);

        assertThat(start(c, Map.of("lmp", lmp.toString())).getBody()).containsEntry("code", "ACTIVE_EPISODE_EXISTS");
        assertThat(exchange("/v1/specialty/gyn/patients/" + c.patientId() + "/pregnancies", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("lmp", lmp.toString())), Map.class)
                .getStatusCode()).as("the owner holds no specialty_gyn:edit").isEqualTo(HttpStatus.FORBIDDEN);

        List<Map<String, Object>> eps = (List<Map<String, Object>>) exchange("/v1/specialty/gyn/patients/" + c.patientId() + "/pregnancies", HttpMethod.GET, authed(c.doctorToken()), Map.class)
                .getBody().get("episodes");
        assertThat(eps).hasSize(1);
        assertThat(eps.get(0)).containsEntry("gaDays", 70);

        Map badges = exchange("/v1/specialty/gyn/pregnancy-badges?patientIds=" + c.patientId(), HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        assertThat((List<Map<String, Object>>) badges.get("items")).hasSize(1);
        assertThat(((List<Map<String, Object>>) badges.get("items")).get(0)).containsEntry("gaWeeks", 10).containsEntry("gaRemainderDays", 0);

        Clinic other = clinic();
        assertThat(exchange("/v1/specialty/gyn/patients/" + c.patientId() + "/pregnancies", HttpMethod.POST, authedJsonBody(other.doctorToken(), Map.of("lmp", lmp.toString())), Map.class)
                .getStatusCode()).as("another clinic's patient").isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void validation_lmpFuture_lmpTooOld_cycleOutOfRange_scanBeforeLmp() {
        Clinic c = clinic();
        assertThat(start(c, Map.of("lmp", today().plusDays(1).toString())).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(start(c, Map.of("lmp", today().minusDays(400).toString())).getBody()).containsEntry("code", "LMP_OUT_OF_RANGE");
        assertThat(start(c, Map.of("lmp", today().minusDays(50).toString(), "cycleDays", 10)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(start(c, Map.of("lmp", today().minusDays(50).toString(), "scanEdd", today().minusDays(60).toString())).getBody()).containsEntry("code", "SCAN_EDD_BEFORE_LMP");
        assertThat(count(c, "SELECT count(*) FROM pregnancy_episodes")).isZero();
        assertThat(status(c)).containsEntry("status", "not_documented");
    }

    @Test
    void ac2_scanEddSuggested_inFirstTrimester_beyond7Days_choiceRecorded_andChangeable() {
        Clinic c = clinic();
        LocalDate lmp = today().minusDays(56);
        LocalDate eddLmp = lmp.plusDays(280);
        Map b = start(c, Map.of("lmp", lmp.toString(), "scanEdd", eddLmp.plusDays(10).toString())).getBody();
        assertThat(b).containsEntry("edd", eddLmp.plusDays(10).toString()).containsEntry("eddSource", "scan").containsEntry("eddLmp", eddLmp.toString());
        assertThat(status(c)).containsEntry("expectedDeliveryDate", eddLmp.plusDays(10).toString());
        String id = (String) b.get("episodeId");
        LocalDate firstTo = LocalDate.parse((String) ((List<Map>) b.get("ancSchedule")).get(0).get("dueTo"));
        assertThat(firstTo).isEqualTo(eddLmp.plusDays(10).minusDays(280).plusDays(84));

        assertThat(exchange("/v1/specialty/gyn/pregnancies/" + id, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("workingEdd", eddLmp.plusDays(3).toString())), Map.class).getBody())
                .containsEntry("code", "EDD_NOT_AN_OPTION");
        ResponseEntity<Map> back = exchange("/v1/specialty/gyn/pregnancies/" + id, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("workingEdd", eddLmp.toString())), Map.class);
        assertThat(back.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(back.getBody()).containsEntry("edd", eddLmp.toString()).containsEntry("eddSource", "lmp");
        assertThat(((List<Map>) back.getBody().get("ancSchedule")).get(0)).containsEntry("dueTo", lmp.plusDays(84).toString());
        assertThat(status(c)).containsEntry("expectedDeliveryDate", eddLmp.toString());
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'pregnancy_episode.edd_chosen'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM patient_pregnancy_events")).as("started + EDD change").isEqualTo(2);

        // a scan within 7 days keeps the LMP EDD
        Clinic c2 = clinic();
        Map b2 = start(c2, Map.of("lmp", lmp.toString(), "scanEdd", eddLmp.plusDays(7).toString())).getBody();
        assertThat(b2).containsEntry("edd", eddLmp.toString()).containsEntry("eddSource", "lmp").containsEntry("eddScan", eddLmp.plusDays(7).toString());
    }

    @Test
    void ac4_ancOverdueBy7Days_isListed_untilCompleted() {
        Clinic c = clinic();
        Map b = start(c, Map.of("lmp", today().minusDays(70).toString())).getBody();
        List<Map<String, Object>> items = (List<Map<String, Object>>) b.get("ancSchedule");
        String itemId = (String) items.get(1).get("id"); // ANC2
        String url = "/v1/specialty/gyn/anc-overdue";
        assertThat((List) exchange(url, HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).isEmpty();

        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE anc_schedule_items SET due_from = ?, due_to = ? WHERE id = ?",
                java.sql.Date.valueOf(today().minusDays(30)), java.sql.Date.valueOf(today().minusDays(6)), UUID.fromString(itemId)));
        assertThat((List) exchange(url, HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).as("overdue by 6 days").isEmpty();
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE anc_schedule_items SET due_to = ? WHERE id = ?", java.sql.Date.valueOf(today().minusDays(7)), UUID.fromString(itemId)));
        List<Map<String, Object>> listed = (List<Map<String, Object>>) exchange(url, HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items");
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0)).containsEntry("itemId", itemId).containsEntry("code", "ANC2").containsEntry("daysOverdue", 7).containsEntry("patientName", "C56 Patient");

        Clinic other = clinic();
        assertThat((List) exchange(url, HttpMethod.GET, authed(other.doctorToken()), Map.class).getBody().get("items")).as("tenant isolation").isEmpty();
        assertThat(exchange("/v1/specialty/gyn/anc-items/" + itemId + "/complete", HttpMethod.POST, authedJsonBody(other.doctorToken(), Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(exchange("/v1/specialty/gyn/anc-items/" + itemId + "/complete", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List) exchange(url, HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange("/v1/specialty/gyn/anc-items/" + itemId + "/complete", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of()), Map.class).getBody())
                .containsEntry("code", "ANC_ITEM_NOT_OPEN");
    }

    @Test
    void lateRegistration_windowsAlreadyPast_areMarkedPastWindow_notOverdue() {
        Clinic c = clinic();
        Map b = start(c, Map.of("lmp", today().minusDays(200).toString())).getBody();
        List<Map<String, Object>> items = (List<Map<String, Object>>) b.get("ancSchedule");
        assertThat(items.get(0)).containsEntry("status", "past_window");
        assertThat(items.get(1)).containsEntry("status", "past_window");
        assertThat(items.get(3)).containsEntry("status", "due");
        assertThat((List) exchange("/v1/specialty/gyn/anc-overdue", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).isEmpty();
    }

    @Test
    void ac5_ultrasoundStaysPending_untilSignedOff_once_audited() throws Exception {
        Clinic c = clinic();
        String up = upload(c.doctorToken(), png(40, 30));
        String mediaId = (String) exchange("/v1/specialty/visits/" + c.visitId() + "/media", HttpMethod.POST,
                authedJsonBody(c.doctorToken(), Map.of("uploadId", up, "kind", "ultrasound")), Map.class).getBody().get("mediaId");
        List<Map<String, Object>> pending = (List<Map<String, Object>>) exchange("/v1/specialty/gyn/pending-ultrasounds", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items");
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0)).containsEntry("mediaId", mediaId).containsEntry("patientName", "C56 Patient");

        String url = "/v1/specialty/gyn/ultrasounds/" + mediaId + "/review";
        assertThat(exchange(url, HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("finding", " ")), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(url, HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("finding", "ok")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(url, HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("finding", "Single live intrauterine pregnancy")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List) exchange("/v1/specialty/gyn/pending-ultrasounds", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).isEmpty();
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'visit_media.reviewed'")).isEqualTo(1);
        assertThat(exchange(url, HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("finding", "again")), Map.class).getBody()).containsEntry("code", "ALREADY_REVIEWED");

        Clinic other = clinic();
        assertThat(exchange(url, HttpMethod.POST, authedJsonBody(other.doctorToken(), Map.of("finding", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void ac6_closedAsDelivered_lactating_orNotPregnant_withEventRow_andANewEpisodeCanStart() {
        Clinic c = clinic();
        String id = (String) start(c, Map.of("lmp", today().minusDays(260).toString())).getBody().get("episodeId");
        String url = "/v1/specialty/gyn/pregnancies/" + id;
        assertThat(exchange(url, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "miscarriage", "lactating", true)), Map.class).getBody())
                .containsEntry("code", "LACTATING_NEEDS_DELIVERY");
        ResponseEntity<Map> done = exchange(url, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "delivered", "lactating", true)), Map.class);
        assertThat(done.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(done.getBody()).containsEntry("status", "closed").containsEntry("outcome", "delivered").containsEntry("outcomeOn", today().toString());
        assertThat(status(c)).containsEntry("status", "lactating");
        assertThat(count(c, "SELECT count(*) FROM patient_pregnancy_events")).as("started + closed").isEqualTo(2);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'pregnancy_episode.closed'")).isEqualTo(1);
        assertThat(exchange(url, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("riskFlags", List.of("x"))), Map.class).getBody()).containsEntry("code", "EPISODE_CLOSED");
        assertThat((List) exchange("/v1/specialty/gyn/pregnancy-badges?patientIds=" + c.patientId(), HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).isEmpty();

        String id2 = (String) start(c, Map.of("lmp", today().minusDays(30).toString())).getBody().get("episodeId");
        assertThat(status(c)).containsEntry("status", "pregnant");
        assertThat(exchange("/v1/specialty/gyn/pregnancies/" + id2, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "miscarriage")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(c)).containsEntry("status", "not_pregnant");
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
        assertThat(exchange("/v1/files/uploads/" + id + "/complete", HttpMethod.POST, authedJsonBody(token, Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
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

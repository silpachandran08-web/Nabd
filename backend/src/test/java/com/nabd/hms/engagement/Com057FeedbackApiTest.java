package com.nabd.hms.engagement;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-057: one-tap feedback from the chat, the NPS rollup per doctor / clinic, the doctor's own-only view, tenant isolation, review independence. */
@SuppressWarnings({"rawtypes", "unchecked"})
class Com057FeedbackApiTest extends ApiTestBase {

    private record Clinic(SeededTenant t, UUID doctor) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "fb" + System.nanoTime() + "@q.com", "+9193" + String.format("%08d", System.nanoTime() % 100_000_000), false);
        return new Clinic(t, doctor.id());
    }

    private UUID visit(Clinic c, UUID doctor) {
        UUID tid = c.t().id();
        UUID p = inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, tid, "Fb Patient " + System.nanoTime(), "+9190" + String.format("%08d", System.nanoTime() % 100_000_000)));
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO queue_entries (tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, status) "
                + "VALUES (?,?,?,(SELECT id FROM departments WHERE tenant_id = ? AND is_default),CURRENT_DATE,?,'completed') RETURNING id",
                UUID.class, tid, p, doctor, tid, 1 + (int) (Math.random() * 1_000_000)));
    }

    private ResponseEntity<Map> post(UUID tenant, UUID encounter, int score, String category, String comment, boolean callback, String token) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.set("X-Internal-Token", token);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        Map<String, Object> body = new java.util.HashMap<>(Map.of("tenantId", tenant.toString(), "encounterId", encounter.toString(), "score", score, "wantsCallback", callback));
        if (category != null) body.put("category", category);
        if (comment != null) body.put("comment", comment);
        return http.exchange(url("/internal/v1/feedback"), HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private ResponseEntity<Map> nps(String token, String query) {
        return exchange("/v1/owner/feedback/nps" + query, HttpMethod.GET, authed(token), Map.class);
    }

    private String ownerToken(Clinic c, boolean export) {
        return loginAndGetAccessToken(seedStaff(c.t(), seedRole(c.t().id(), "Rep " + UUID.randomUUID().toString().substring(0, 6), false,
                new ModuleGrant("reports", true, false, false, false, false, false, export)), "fo" + System.nanoTime() + "@q.com",
                "+9197" + String.format("%08d", System.nanoTime() % 100_000_000), false));
    }

    @Test
    void t01_npsUnit() {
        assertThat(FeedbackService.nps(0, 0, 0)).isNull();
        assertThat(FeedbackService.nps(3, 1, 1)).isEqualTo(40);
        assertThat(FeedbackService.nps(0, 0, 2)).isEqualTo(-100);
        assertThat(FeedbackService.nps(1, 2, 0)).isEqualTo(33);
    }

    @Test
    void t02_recordsOneAnswerPerVisit_encryptsComment_publishesEvent() {
        Clinic c = clinic();
        UUID e = visit(c, c.doctor());
        ResponseEntity<Map> r = post(c.t().id(), e, 4, "waiting_time", "Waited too long", true, INTERNAL_COMMS_TOKEN);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody().get("feedbackId")).isNotNull();
        assertThat(r.getBody().get("complaintRef")).isNull();
        Map<String, Object> row = inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT score, category, comment_enc, wants_callback, doctor_id FROM feedback_responses WHERE encounter_id = ?", e));
        assertThat(((Number) row.get("score")).intValue()).isEqualTo(4);
        assertThat(row.get("wants_callback")).isEqualTo(true);
        assertThat(new String((byte[]) row.get("comment_enc"), java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("Waited");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'engagement.feedback.received.v1' AND aggregate_id = ?::uuid",
                Integer.class, r.getBody().get("feedbackId")))).isEqualTo(1);
        ResponseEntity<Map> again = post(c.t().id(), e, 9, null, null, false, INTERNAL_COMMS_TOKEN);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(again.getBody())).contains("ALREADY_ANSWERED");
    }

    @Test
    void t03_refusesBadInput_unknownVisit_missingToken_andAHighScoreNeverStoresACallback() {
        Clinic c = clinic();
        UUID e = visit(c, c.doctor());
        assertThat(post(c.t().id(), e, 5, null, null, false, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post(c.t().id(), e, 5, null, null, false, "wrong").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post(c.t().id(), e, 11, null, null, false, INTERNAL_COMMS_TOKEN).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(c.t().id(), e, 5, "mood", null, false, INTERNAL_COMMS_TOKEN).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(c.t().id(), UUID.randomUUID(), 5, null, null, false, INTERNAL_COMMS_TOKEN).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post(c.t().id(), e, 9, null, null, true, INTERNAL_COMMS_TOKEN).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT wants_callback FROM feedback_responses WHERE encounter_id = ?", Boolean.class, e))).isFalse();
    }

    @Test
    void t04_npsPerDoctorAndClinic_doctorSeesOnlyOwn_otherClinicSeesNothing() {
        Clinic c = clinic();
        UUID other = seedStaff(c.t(), seedRole(c.t().id(), "Doc2 " + UUID.randomUUID().toString().substring(0, 6), false, fullGrant("queue")), "fb2" + System.nanoTime() + "@q.com", "+9192" + String.format("%08d", System.nanoTime() % 100_000_000), false).id();
        for (int s : new int[]{10, 9, 8, 3}) assertThat(post(c.t().id(), visit(c, c.doctor()), s, s == 3 ? "billing" : null, null, false, INTERNAL_COMMS_TOKEN).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(post(c.t().id(), visit(c, other), 2, "privacy", null, false, INTERNAL_COMMS_TOKEN).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<Map> all = nps(ownerToken(c, true), "?groupBy=doctor");
        assertThat(all.getStatusCode()).as(String.valueOf(all.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(all.getBody().get("n")).isEqualTo(5);
        assertThat(all.getBody().get("promoters")).isEqualTo(2);
        assertThat(all.getBody().get("detractors")).isEqualTo(2);
        assertThat(all.getBody().get("nps")).isEqualTo(0);
        assertThat((List) all.getBody().get("rows")).hasSize(2);
        assertThat(String.valueOf(all.getBody().get("categories"))).contains("billing").contains("privacy");
        ResponseEntity<Map> fac = nps(ownerToken(c, true), "?groupBy=facility");
        assertThat((List) fac.getBody().get("rows")).hasSize(1);

        ResponseEntity<Map> own = nps(ownerToken(c, false), "");
        assertThat(own.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(own.getBody().get("n")).isEqualTo(0); // this reporter is a different staff member: sees none of the others' answers
        assertThat(nps(ownerToken(c, true), "?from=2999-01-02&to=2999-01-01").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        Clinic b = clinic();
        assertThat(nps(ownerToken(b, true), "").getBody().get("n")).isEqualTo(0);
        // a visit of clinic A cannot take an answer through clinic B
        assertThat(post(b.t().id(), visit(c, c.doctor()), 5, null, null, false, INTERNAL_COMMS_TOKEN).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void t05_reviewRequestLogicNeverReadsFeedback() throws Exception {
        Path dir = Path.of("src/main/java/com/nabd/hms/engagement");
        for (String f : new String[]{"ReviewService.java", "ReviewRepository.java", "ReviewSettingsController.java"}) {
            String src = Files.readString(dir.resolve(f));
            assertThat(src).as(f).doesNotContain("feedback_responses").doesNotContain("FeedbackService").doesNotContain("FeedbackRepository");
        }
        for (String f : new String[]{"FeedbackService.java", "FeedbackRepository.java"}) {
            String src = Files.readString(dir.resolve(f));
            assertThat(src).as(f).doesNotContain("review_requests").doesNotContain("ReviewService");
        }
    }
}

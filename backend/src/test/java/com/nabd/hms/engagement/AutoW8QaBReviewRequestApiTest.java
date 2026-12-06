package com.nabd.hms.engagement;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.messaging.NotificationService;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** QA-B (wave 8) COM-056: link allow-list, settings validation, identical message, consent at send time, gating, tenant link isolation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW8QaBReviewRequestApiTest extends ApiTestBase {

    private static final String PATH = "/v1/setup/review-settings";
    private static final String LINK = "https://search.google.com/local/writereview?placeid=ChIJqabone";

    @Autowired ReviewService service;
    @Autowired NotificationService notifications;

    private record Clinic(SeededTenant t, UUID doctor, String token, SeededStaff owner) {}

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "qb" + System.nanoTime() + "@q.com", "+9193" + String.format("%08d", System.nanoTime() % 100_000_000), false);
        SeededStaff owner = seedStaff(t, seedRole(t.id(), "Setup " + UUID.randomUUID().toString().substring(0, 6), false,
                new ModuleGrant("setup", true, true, true, true, true, true, true)), "qo" + System.nanoTime() + "@q.com", "+9197" + String.format("%08d", System.nanoTime() % 100_000_000), false);
        inTenantTx(t.id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'review_request', ?, 'en', 'MARKETING', 'Clinic', 'Hello {{1}}, thank you for visiting us on {{2}}. We would value your feedback: {{3}} Thank you.', 3, 'approved')
                """, t.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        return new Clinic(t, doctor.id(), loginAndGetAccessToken(owner), owner);
    }

    private ResponseEntity<Map> raw(String token, String json) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        return exchange(PATH, HttpMethod.PUT, new HttpEntity<>(json, h), Map.class);
    }

    private ResponseEntity<Map> save(Clinic c, String url, int delay, int cap, boolean gating, Instant ack) {
        Map<String, Object> g = new HashMap<>(Map.of("enabled", gating));
        if (ack != null) g.put("riskAcknowledgedAt", ack.toString());
        Map<String, Object> body = new HashMap<>(Map.of("delayMinutes", delay, "capMonths", cap, "gating", g));
        if (url != null) body.put("googleReviewUrl", url);
        return exchange(PATH, HttpMethod.PUT, authedJsonBody(c.token(), body), Map.class);
    }

    private UUID patient(Clinic c, String name, boolean marketing) {
        UUID tid = c.t().id();
        UUID p = inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, tid, name, "+9190" + String.format("%08d", System.nanoTime() % 100_000_000)));
        inTenantTx(tid, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'messaging')", tid, p));
        if (marketing) inTenantTx(tid, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'marketing')", tid, p));
        return p;
    }

    private UUID visit(Clinic c, UUID patient, String status) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO queue_entries (tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, status) "
                + "VALUES (?,?,?,(SELECT id FROM departments WHERE tenant_id = ? AND is_default),CURRENT_DATE,?,?) RETURNING id",
                UUID.class, tid, patient, c.doctor(), tid, 1 + (int) (Math.random() * 1_000_000), status));
    }

    private void done(Clinic c, UUID entry) {
        inTenantTx(c.t().id(), () -> service.onVisitCompleted(entry));
    }

    private int rows(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM review_requests", Integer.class));
    }

    private List<UUID> requestIds(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT request_id FROM review_requests WHERE request_id IS NOT NULL ORDER BY sent_at", UUID.class));
    }

    @Test
    void r01_linkAllowList() {
        for (String ok : List.of("https://g.page/r/abc/review", "https://search.google.com/local/writereview?placeid=X", "https://maps.app.goo.gl/abc", "https://G.PAGE/r/x", "https://g.page:443/r/x")) {
            assertThat(ReviewService.validLink(ok)).as(ok).isTrue();
        }
        for (String bad : List.of("http://g.page/r/x", "https://g.page.evil.com/r", "https://evilg.page/r", "https://www.google.com.evil.com/x", "https://evil.com/g.page",
                "https://g.page@evil.com/r", "https://user:pw@g.page/r", "https://g.page./r", "https://evil.com#@g.page", "https://evil.com\\@g.page/", "//g.page/r",
                "ftp://g.page/r", "javascript:alert(1)", "https://g.page/ r", "https://g.page/" + "a".repeat(500), "", "https://", "https://[::1]/", "https://xn--g-page.com/",
                "https://g.page\n.evil.com/", "https://127.0.0.1/", "https://localhost/")) {
            assertThat(ReviewService.validLink(bad)).as(bad.length() > 60 ? "long" : bad).isFalse();
        }
    }

    @Test
    void r01b_googleOpenRedirectorsAreNotAcceptedAsAReviewLink() {
        // www.google.com/url?q=... and /amp/s/... bounce to any site: a clinic setup mistake or a hijacked owner session could send every patient there
        for (String redirector : List.of("https://www.google.com/url?q=https://evil.example/", "https://google.com/url?sa=t&url=https%3A%2F%2Fevil.example",
                "https://www.google.com/amp/s/evil.example/", "https://goo.gl/abc")) {
            assertThat(ReviewService.validLink(redirector)).as(redirector).isFalse();
        }
    }

    @Test
    void r02_settingsValidationNeverFiveHundred() {
        Clinic c = clinic();
        String g = "\"gating\":{\"enabled\":false}";
        List<String> bodies = List.of(
                "{\"googleReviewUrl\":\"" + "a".repeat(10_000) + "\",\"delayMinutes\":1,\"capMonths\":6," + g + "}",
                "{\"googleReviewUrl\":\"" + LINK + "\",\"delayMinutes\":1,\"capMonths\":6}",
                "{\"googleReviewUrl\":\"" + LINK + "\",\"delayMinutes\":1,\"capMonths\":6,\"gating\":null}",
                "{}", "null", "[]", "not json", "",
                "{\"delayMinutes\":-1,\"capMonths\":6," + g + "}", "{\"delayMinutes\":10081,\"capMonths\":6," + g + "}",
                "{\"delayMinutes\":1,\"capMonths\":0," + g + "}", "{\"delayMinutes\":1,\"capMonths\":25," + g + "}",
                "{\"delayMinutes\":\"x\",\"capMonths\":6," + g + "}",
                "{\"delayMinutes\":99999999999999,\"capMonths\":6," + g + "}", "{\"googleReviewUrl\":123,\"delayMinutes\":1,\"capMonths\":6," + g + "}",
                "{\"delayMinutes\":1,\"capMonths\":6,\"gating\":{\"enabled\":true,\"riskAcknowledgedAt\":\"yesterday\"}}");
        for (String b : bodies) {
            assertThat(raw(c.token(), b).getStatusCode().value()).as("PUT %s", b.length() > 90 ? b.substring(0, 90) : b).isBetween(400, 499);
        }
        // boundaries accepted
        assertThat(save(c, LINK, 0, 1, false, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(save(c, LINK, 10080, 24, false, null).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void r03_everyPatientGetsTheSameMessage() {
        Clinic c = clinic();
        save(c, LINK, 0, 6, false, null);
        done(c, visit(c, patient(c, "Aaliyah Ramanathan-Longsurname", true), "completed"));
        done(c, visit(c, patient(c, "Bilal Qureshi", true), "completed"));
        List<UUID> ids = requestIds(c);
        assertThat(ids).hasSize(2);
        List<String> p1 = notifications.claim(ids.get(0)).params(), p2 = notifications.claim(ids.get(1)).params();
        assertThat(p1).hasSize(3);
        assertThat(p2).hasSize(3);
        assertThat(p1.get(0)).isEqualTo("Aaliyah");
        assertThat(p2.get(0)).isEqualTo("Bilal");
        assertThat(p1.get(1)).isEqualTo(p2.get(1));
        assertThat(p1.get(2)).isEqualTo(LINK).isEqualTo(p2.get(2));
        assertThat(String.join("|", p1)).doesNotContain("Ramanathan").doesNotContain("9190");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT DISTINCT purpose FROM notification_requests WHERE purpose = 'review_request'", String.class))).hasSize(1);
    }

    @Test
    void r04_consentWithdrawnAfterQueuing_isRespectedAtClaimAndAtDelivery() {
        Clinic c = clinic();
        save(c, LINK, 0, 6, false, null);
        UUID p = patient(c, "Chitra Menon", true);
        done(c, visit(c, p, "completed"));
        UUID req = requestIds(c).get(0);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE consents SET withdrawn_at = now() WHERE patient_id = ? AND consent_type = 'marketing'", p));
        // the Comms Gateway path: the claim is the last check before a send
        assertThatThrownBy(() -> notifications.claim(req)).as("claim after revocation must be refused (410)")
                .isInstanceOfSatisfying(com.nabd.hms.common.ApiException.class, e -> assertThat(e.status().value()).isEqualTo(410));
    }

    @Test
    void r04b_consentWithdrawnAfterQueuing_inProcessDeliveryCancels() {
        Clinic c = clinic();
        save(c, LINK, 0, 6, false, null);
        UUID p = patient(c, "Dev Anand", true);
        done(c, visit(c, p, "completed"));
        UUID req = requestIds(c).get(0);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE consents SET withdrawn_at = now() WHERE patient_id = ? AND consent_type = 'marketing'", p));
        su().update("UPDATE notification_requests SET not_before = now() - interval '1 minute' WHERE id = ?", req);
        inTenantTx(c.t().id(), () -> notifications.deliver(req));
        String status = su().queryForObject("SELECT status FROM notification_requests WHERE id = ?", String.class, req);
        assertThat(status).as("withdrawn consent must never end in dispatched").isNotEqualTo("dispatched");
        assertThat(su().queryForObject("SELECT count(*) FROM whatsapp_messages WHERE tenant_id = ?", Integer.class, c.t().id())).isZero();
    }

    @Test
    void r05_consentWithdrawnBeforeTheVisit_nothingQueued() {
        Clinic c = clinic();
        save(c, LINK, 0, 6, false, null);
        UUID p = patient(c, "Esha Gupta", true);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE consents SET withdrawn_at = now() WHERE patient_id = ? AND consent_type = 'marketing'", p));
        done(c, visit(c, p, "completed"));
        assertThat(rows(c)).isZero();
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'review_request' AND status = 'requested'", Integer.class))).isZero();
    }

    @Test
    void r06_gatingEnabledStillAsksEveryone() {
        Clinic c = clinic();
        assertThat(save(c, LINK, 0, 6, true, Instant.now()).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (String n : List.of("Gita One", "Hari Two", "Indu Three")) done(c, visit(c, patient(c, n, true), "completed"));
        assertThat(rows(c)).isEqualTo(3);
        assertThat(requestIds(c)).hasSize(3);
    }

    @Test
    void r07_eachClinicUsesItsOwnLink() {
        Clinic a = clinic(), b = clinic();
        String linkB = "https://g.page/r/clinic-b/review";
        save(a, LINK, 0, 6, false, null);
        save(b, linkB, 0, 6, false, null);
        done(a, visit(a, patient(a, "Jaya A", true), "completed"));
        done(b, visit(b, patient(b, "Kiran B", true), "completed"));
        assertThat(notifications.claim(requestIds(a).get(0)).params().get(2)).isEqualTo(LINK);
        assertThat(notifications.claim(requestIds(b).get(0)).params().get(2)).isEqualTo(linkB);
        // a clinic without a link sends nothing even though another clinic has one
        Clinic c = clinic();
        done(c, visit(c, patient(c, "Lata C", true), "completed"));
        assertThat(rows(c)).isZero();
    }

    @Test
    void r08_delayZeroAndNonCompletedVisits() {
        Clinic c = clinic();
        save(c, LINK, 0, 6, false, null);
        UUID p = patient(c, "Mohan D", true);
        done(c, visit(c, p, "waiting"));
        done(c, visit(c, p, "no_show"));
        done(c, UUID.randomUUID()); // unknown entry: no exception, nothing
        assertThat(rows(c)).isZero();
        Instant before = Instant.now().minusSeconds(5);
        done(c, visit(c, p, "completed"));
        Timestamp nb = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT not_before FROM notification_requests WHERE purpose = 'review_request'", Timestamp.class));
        assertThat(nb.toInstant()).isBetween(before, Instant.now().plusSeconds(60));
    }

    @Test
    void r09_auditAndPermission() {
        Clinic c = clinic();
        save(c, LINK, 30, 6, false, null);
        List<String> audit = inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT to_jsonb(a)::text FROM audit_log a WHERE action LIKE 'review_settings%'", String.class));
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0)).doesNotContain("placeid").doesNotContain("google").doesNotContain("ChIJ");
        UUID viewOnly = seedRole(c.t().id(), "ViewSetup " + UUID.randomUUID().toString().substring(0, 6), false, new ModuleGrant("setup", true, false, false, false, false, false, false));
        String vt = loginAndGetAccessToken(seedStaff(c.t(), viewOnly, "vo" + System.nanoTime() + "@q.com", "+9195" + String.format("%08d", System.nanoTime() % 100_000_000), false));
        assertThat(exchange(PATH, HttpMethod.GET, authed(vt), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(raw(vt, "{\"delayMinutes\":1,\"capMonths\":6,\"gating\":{\"enabled\":false}}").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(PATH, HttpMethod.PUT, new HttpEntity<>("{}", new HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT review_delay_min FROM engagement_settings", Integer.class))).isEqualTo(30);
    }

    @Test
    void r10_oneOptOutDoesNotStopOthers() {
        Clinic c = clinic();
        UUID tid = c.t().id();
        save(c, LINK, 0, 6, false, null);
        UUID out = patient(c, "Nina Out", true), in = patient(c, "Omar In", true);
        inTenantTx(tid, () -> jdbc.update("INSERT INTO patient_notification_preferences (tenant_id, patient_id, categories) VALUES (?,?, '{\"reviews\": false}'::jsonb)", tid, out));
        done(c, visit(c, out, "completed"));
        done(c, visit(c, in, "completed"));
        assertThat(rows(c)).isEqualTo(1);
        assertThat(notifications.claim(requestIds(c).get(0)).params().get(0)).isEqualTo("Omar");
    }
}

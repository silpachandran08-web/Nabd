package com.nabd.hms.engagement;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-056: every patient gets the same review request after a visit (delay, 6-month cap, opt-out, consent), link validation and the gating acknowledgement. */
@SuppressWarnings({"rawtypes", "unchecked"})
class Com056ReviewRequestApiTest extends ApiTestBase {

    private static final String PATH = "/v1/setup/review-settings";
    private static final String LINK = "https://search.google.com/local/writereview?placeid=ChIJexample";

    @Autowired ReviewService service;

    private record Clinic(SeededTenant t, UUID doctor, String token) {
    }

    private Clinic clinic(boolean template) {
        SeededTenant t = seedTenant();
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "rv" + System.nanoTime() + "@q.com", "+9193" + String.format("%08d", System.nanoTime() % 100_000_000), false);
        String token = loginAndGetAccessToken(seedStaff(t, seedRole(t.id(), "Owner-like " + UUID.randomUUID().toString().substring(0, 6), false,
                new ModuleGrant("setup", true, true, true, true, true, true, true)), "ro" + System.nanoTime() + "@q.com", "+9197" + String.format("%08d", System.nanoTime() % 100_000_000), false));
        if (template) {
            inTenantTx(t.id(), () -> jdbc.update("""
                    INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                    VALUES (?, 'review_request', ?, 'en', 'MARKETING', 'Clinic', 'Hello {{1}}, thank you for visiting us on {{2}}. We would value your feedback: {{3}} Thank you.', 3, 'approved')
                    """, t.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        }
        return new Clinic(t, doctor.id(), token);
    }

    private ResponseEntity<Map> save(Clinic c, String url, int delay, int cap, boolean gating, Instant ack) {
        Map<String, Object> g = new java.util.HashMap<>(Map.of("enabled", gating));
        if (ack != null) g.put("riskAcknowledgedAt", ack.toString());
        Map<String, Object> body = new java.util.HashMap<>(Map.of("delayMinutes", delay, "capMonths", cap, "gating", g));
        if (url != null) body.put("googleReviewUrl", url);
        return exchange(PATH, HttpMethod.PUT, authedJsonBody(c.token(), body), Map.class);
    }

    private UUID patient(Clinic c, boolean marketingConsent) {
        UUID tid = c.t().id();
        UUID p = inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, tid, "Rv Patient " + System.nanoTime(), "+9190" + String.format("%08d", System.nanoTime() % 100_000_000)));
        inTenantTx(tid, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'messaging')", tid, p));
        if (marketingConsent) inTenantTx(tid, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'marketing')", tid, p));
        return p;
    }

    private UUID completedVisit(Clinic c, UUID patient) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO queue_entries (tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, status) "
                + "VALUES (?,?,?,(SELECT id FROM departments WHERE tenant_id = ? AND is_default),CURRENT_DATE,?,'completed') RETURNING id",
                UUID.class, tid, patient, c.doctor(), tid, 1 + (int) (Math.random() * 1_000_000)));
    }

    private void completed(Clinic c, UUID entry) {
        inTenantTx(c.t().id(), () -> service.onVisitCompleted(entry));
    }

    private int rows(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM review_requests", Integer.class));
    }

    private int requests(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'review_request' AND status <> 'blocked'", Integer.class));
    }

    @Test
    void oneRequestIsScheduledAfterTheDelayAndRedeliveryAddsNone() {
        Clinic c = clinic(true);
        assertThat(save(c, LINK, 120, 6, false, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID entry = completedVisit(c, patient(c, true));
        Instant before = Instant.now();
        completed(c, entry);
        completed(c, entry);
        assertThat(rows(c)).isEqualTo(1);
        assertThat(requests(c)).isEqualTo(1);
        Map<String, Object> row = inTenantTx(c.t().id(), () -> jdbc.queryForMap(
                "SELECT k.sent_at, r.not_before, r.subject_id, k.id FROM review_requests k JOIN notification_requests r ON r.id = k.request_id"));
        assertThat(((Timestamp) row.get("sent_at")).toInstant()).isAfterOrEqualTo(before.plus(119, ChronoUnit.MINUTES));
        assertThat(((Timestamp) row.get("not_before")).toInstant()).isAfterOrEqualTo(before.plus(119, ChronoUnit.MINUTES));
        assertThat(row.get("subject_id")).isEqualTo(row.get("id"));
    }

    @Test
    void noLinkMeansNothingIsSent() {
        Clinic c = clinic(true);
        completed(c, completedVisit(c, patient(c, true)));
        assertThat(rows(c)).isZero();
    }

    @Test
    void secondVisitInsideTheCapIsNotAskedAgainButAfterTheCapIs() {
        Clinic c = clinic(true);
        save(c, LINK, 120, 6, false, null);
        UUID p = patient(c, true);
        completed(c, completedVisit(c, p));
        assertThat(rows(c)).isEqualTo(1);
        // asked 2 months ago: a new visit sends nothing
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE review_requests SET sent_at = now() - interval '2 months'"));
        completed(c, completedVisit(c, p));
        assertThat(rows(c)).isEqualTo(1);
        // asked 7 months ago: outside the cap, asked again
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE review_requests SET sent_at = now() - interval '7 months'"));
        completed(c, completedVisit(c, p));
        assertThat(rows(c)).isEqualTo(2);
    }

    @Test
    void optOutAndMissingMarketingConsentSendNothingAndDoNotUseUpTheCap() {
        Clinic c = clinic(true);
        UUID tid = c.t().id();
        save(c, LINK, 120, 6, false, null);
        UUID po = patient(c, true);
        inTenantTx(tid, () -> jdbc.update("INSERT INTO patient_notification_preferences (tenant_id, patient_id, categories) VALUES (?,?, '{\"reviews\": false}'::jsonb)", tid, po));
        completed(c, completedVisit(c, po));
        UUID pn = patient(c, false);
        completed(c, completedVisit(c, pn));
        assertThat(rows(c)).isZero();
        assertThat(requests(c)).isZero();
        // consent arrives later: the next visit is asked
        inTenantTx(tid, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'marketing')", tid, pn));
        completed(c, completedVisit(c, pn));
        assertThat(rows(c)).isEqualTo(1);
    }

    @Test
    void clinicWithoutAnApprovedTemplateSendsNothing() {
        Clinic c = clinic(false);
        save(c, LINK, 120, 6, false, null);
        completed(c, completedVisit(c, patient(c, true)));
        assertThat(rows(c)).isZero();
    }

    @Test
    void invalidLinkIs422AndTheSavedValueStays() {
        Clinic c = clinic(true);
        save(c, LINK, 120, 6, false, null);
        for (String bad : List.of("http://g.page/x/review", "https://evil.example/review", "not a url", "https://user@g.page/x", "javascript:alert(1)")) {
            ResponseEntity<Map> r = save(c, bad, 120, 6, false, null);
            assertThat(r.getStatusCode().value()).isEqualTo(422);
            assertThat(r.getBody()).containsEntry("code", "INVALID_REVIEW_LINK");
        }
        assertThat(exchange(PATH, HttpMethod.GET, authed(c.token()), Map.class).getBody()).containsEntry("googleReviewUrl", LINK);
        // blank clears the link
        assertThat(save(c, "", 120, 6, false, null).getBody().get("googleReviewUrl")).isNull();
    }

    @Test
    void gatingIsOffByDefaultAndCannotBeEnabledWithoutAcknowledgementAndIsAudited() {
        Clinic c = clinic(true);
        Map def = exchange(PATH, HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat((Map) def.get("gating")).containsEntry("enabled", false);
        assertThat(def).containsEntry("delayMinutes", 120).containsEntry("capMonths", 6);
        ResponseEntity<Map> denied = save(c, LINK, 120, 6, true, null);
        assertThat(denied.getStatusCode().value()).isEqualTo(422);
        assertThat(denied.getBody()).containsEntry("code", "RISK_NOT_ACKNOWLEDGED");
        assertThat(((Map) exchange(PATH, HttpMethod.GET, authed(c.token()), Map.class).getBody().get("gating")).get("enabled")).isEqualTo(false);
        ResponseEntity<Map> ok = save(c, LINK, 120, 6, true, Instant.now());
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((Map) ok.getBody().get("gating")).containsEntry("enabled", true);
        assertThat(((Map) ok.getBody().get("gating")).get("riskAcknowledgedAt")).isNotNull();
        int audited = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'review_settings.gating_risk_acknowledged'", Integer.class));
        assertThat(audited).isEqualTo(1);
    }

    @Test
    void settingsNeedSetupPermissionAndAreTenantScoped() {
        Clinic a = clinic(true), b = clinic(true);
        save(a, LINK, 60, 3, false, null);
        assertThat(exchange(PATH, HttpMethod.GET, authed(b.token()), Map.class).getBody()).containsEntry("delayMinutes", 120).containsEntry("googleReviewUrl", null);
        SeededStaff nurse = seedStaff(a.t(), seedRole(a.t().id(), "NoSetup " + UUID.randomUUID().toString().substring(0, 6), false), "ns" + System.nanoTime() + "@q.com",
                "+9195" + String.format("%08d", System.nanoTime() % 100_000_000), false);
        assertThat(exchange(PATH, HttpMethod.GET, authed(loginAndGetAccessToken(nurse)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(inTenantTx(b.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM engagement_settings", Integer.class))).isZero();
    }
}

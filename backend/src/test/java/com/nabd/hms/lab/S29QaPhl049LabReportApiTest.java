package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PHL-049: a validated order becomes a report PDF in the ordering doctor's inbox; the patient's secure link follows by auto-release, the
 * doctor's release or the N-hour timer; HIV/sensitive never auto; an amendment supersedes the old report; consent gates the message.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class S29QaPhl049LabReportApiTest extends ApiTestBase {

    @Autowired
    private LabReportReleaseJob timer;

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 500_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    /** owner: everything; tech: enters results (lab edit); pathologist: validates (lab approve); doctor: lab view and order. */
    private record Clinic(SeededTenant t, String owner, String ownerStaffId, String tech, String pathologist, UUID pathologistId, String doctor) {
    }

    private record Sample(String id, String orderId, Map<String, String> items) {
    }

    private String phone() {
        return "+9197" + (10000000 + SEQ.incrementAndGet());
    }

    private String staff(SeededTenant t, String role, ModuleGrant lab, UUID[] idOut) {
        ModuleGrant[] grants = Arrays.stream(MODULES).map(m -> "lab".equals(m) ? lab : fullGrant(m)).toArray(ModuleGrant[]::new);
        SeededStaff s = seedStaff(t, seedRole(t.id(), role, false, grants), role.toLowerCase() + SEQ.incrementAndGet() + "@s29q49.test", phone(), false);
        if (idOut != null) idOut[0] = s.id();
        return loginAndGetAccessToken(s);
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@s29q49.test", phone(), false);
        UUID[] pid = new UUID[1];
        String tech = staff(t, "Technician", new ModuleGrant("lab", true, false, true, false, false, false, false), null);
        String path = staff(t, "Pathologist", new ModuleGrant("lab", true, false, false, false, true, false, false), pid);
        String doc = staff(t, "Doctor", new ModuleGrant("lab", true, true, false, false, false, false, false), null);
        inTenantTx(t.id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'secure_link', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, a secure message is ready: {{2}}', 2, 'approved')""",
                t.id(), "m_" + UUID.randomUUID().toString().substring(0, 8)));
        return new Clinic(t, loginAndGetAccessToken(o), o.id().toString(), tech, path, pid[0], doc);
    }

    private String test(Clinic c, String code, String low, String high, String critHigh) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("code", code + SEQ.incrementAndGet(),
                "name", "Test " + code, "sampleType", "serum", "container", "sst_gold", "volumeMl", 3, "unit", "mmol/L", "tatMinutes", 240, "price", 100)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("id");
        Map<String, Object> band = new HashMap<>(Map.of("sex", "any", "ageMinDays", 0, "low", new BigDecimal(low), "high", new BigDecimal(high)));
        if (critHigh != null) band.put("criticalHigh", new BigDecimal(critHigh));
        ResponseEntity<Map> rr = exchange("/v1/lab/tests/" + id + "/ranges", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("ranges", List.of(band))), Map.class);
        assertThat(rr.getStatusCode()).as("%s", rr.getBody()).isEqualTo(HttpStatus.OK);
        return id;
    }

    private Sample sample(Clinic c, LinkedHashMap<String, String> tests) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("name", "Validation Person" + SEQ.incrementAndGet(),
                "phone", phone(), "dob", java.time.LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "male")), Map.class);
        assertThat(p.getStatusCode().is2xxSuccessful()).as("%s", p.getBody()).isTrue();
        String patientId = (String) p.getBody().get("id");
        ResponseEntity<Map> q = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("patientId", patientId,
                "doctorId", c.ownerStaffId())), Map.class);
        assertThat(q.getStatusCode().is2xxSuccessful()).as("%s", q.getBody()).isTrue();
        String entry = (String) q.getBody().get("id");
        List<Map<String, Object>> items = new ArrayList<>();
        tests.values().forEach(id -> items.add(Map.of("testId", id)));
        ResponseEntity<Map> o = exchange("/v1/lab/orders", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("patientId", patientId, "queueEntryId", entry,
                "items", items, "priority", "routine", "destination", Map.of("kind", "inhouse"))), Map.class);
        assertThat(o.getStatusCode()).as("%s", o.getBody()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) o.getBody().get("orderId");
        List<Map<String, Object>> orders = (List<Map<String, Object>>) exchange("/v1/lab/orders?queueEntryId=" + entry, HttpMethod.GET, authed(c.owner()), Map.class)
                .getBody().get("items");
        List<Map<String, Object>> its = (List<Map<String, Object>>) orders.get(0).get("items");
        Map<String, String> byCode = new LinkedHashMap<>();
        List<String> codes = new ArrayList<>(tests.keySet());
        for (int i = 0; i < codes.size(); i++) byCode.put(codes.get(i), (String) its.get(i).get("id"));
        ResponseEntity<Map> col = exchange("/v1/lab/orders/" + orderId + "/collections", HttpMethod.POST, authedJsonBody(c.owner(), Map.of(
                "identityCheck", Map.of("method", "name_dob"), "collectedAt", "2026-11-24T10:00:00Z",
                "containers", List.of(Map.of("container", "SST", "testItemIds", new ArrayList<>(byCode.values()))))), Map.class);
        assertThat(col.getStatusCode()).as("%s", col.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> s = ((List<Map<String, Object>>) col.getBody().get("samples")).get(0);
        return new Sample((String) s.get("sampleId"), orderId, byCode);
    }

    /** Enters value per test code; returns result id per code. */
    private Map<String, String> enter(String token, Sample s, Map<String, String> values) {
        List<Map<String, Object>> entries = new ArrayList<>();
        values.forEach((code, v) -> entries.add(Map.of("orderItemId", s.items().get(code), "value", new BigDecimal(v))));
        ResponseEntity<Map> r = exchange("/v1/lab/samples/" + s.id() + "/results", HttpMethod.PUT, authedJsonBody(token, Map.of("results", entries)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        Map<String, String> ids = new LinkedHashMap<>();
        for (Map<String, Object> x : (List<Map<String, Object>>) r.getBody().get("results")) {
            s.items().forEach((code, item) -> {
                if (item.equals(x.get("orderItemId"))) ids.put(code, (String) x.get("id"));
            });
        }
        return ids;
    }

    private ResponseEntity<Map> validate(String token, Sample s, List<String> resultIds, String pin) {
        return exchange("/v1/lab/samples/" + s.id() + "/validation", HttpMethod.POST, authedJsonBody(token, Map.of("resultIds", resultIds, "pin", pin)), Map.class);
    }

    private ResponseEntity<Map> amend(String token, String resultId, String value, String reason) {
        return exchange("/v1/lab/results/" + resultId + "/amendments", HttpMethod.POST, authedJsonBody(token, Map.of("value", new BigDecimal(value),
                "reason", reason, "pin", STAFF_PIN)), Map.class);
    }

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }

    private static String slug(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("type"));
    }

    // ---- helpers for this story ----

    private String patientOf(Clinic c, Sample s) {
        return one(c, "SELECT patient_id::text FROM lab_orders WHERE tenant_id = ? AND id = ?::uuid", String.class, c.t().id(), s.orderId());
    }

    private void consent(Clinic c, Sample s) {
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?, ?::uuid, 'messaging')", c.t().id(), patientOf(c, s)));
    }

    private void policy(Clinic c, String testId, boolean sensitive, boolean auto) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests/" + testId + "/release-policy", HttpMethod.PUT,
                authedJsonBody(c.owner(), Map.of("sensitive", sensitive, "autoRelease", auto)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
    }

    private void hours(Clinic c, Integer h) {
        Map<String, Object> body = new HashMap<>();
        body.put("autoReleaseHours", h);
        assertThat(exchange("/v1/lab/reports/settings", HttpMethod.PUT, authedJsonBody(c.owner(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** Enter and validate every test of the sample (tech enters, pathologist validates). */
    private void release(Clinic c, Sample s, Map<String, String> values) {
        Map<String, String> ids = enter(c.tech(), s, values);
        assertThat(validate(c.pathologist(), s, List.copyOf(ids.values()), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private Map<String, Object> report(Clinic c, Sample s, int version) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT * FROM lab_reports WHERE tenant_id = ? AND order_id = ?::uuid AND version = ?", c.t().id(), s.orderId(), version));
    }

    private int links(Clinic c, Map<String, Object> report) {
        if (report.get("link_id") == null) return 0;
        return one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND subject_id = ?::uuid", Integer.class, c.t().id(), String.valueOf(report.get("link_id")));
    }

    private List<Map<String, Object>> inbox(String token) {
        return (List<Map<String, Object>>) exchange("/v1/lab/reports/inbox", HttpMethod.GET, authed(token), Map.class).getBody().get("items");
    }

    private static String text(byte[] pdf) {
        return new String(pdf, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    @Autowired
    private com.nabd.hms.messaging.NotificationService notificationService;

    private ResponseEntity<Map> release(String token, Object id) {
        return exchange("/v1/lab/reports/" + id + "/release", HttpMethod.POST, authedJsonBody(token, Map.of()), Map.class);
    }

    // T49-01 an HIV-named test is never auto-released, even when its policy says auto and even if due_at is forced into the past
    @Test
    void anHivNamedTestIsNeverAutoReleasedNorByTheTimer() {
        Clinic c = clinic();
        String hiv = test(c, "HIVAB", "0", "1", null);
        ResponseEntity<Map> pol = exchange("/v1/lab/tests/" + hiv + "/release-policy", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("sensitive", false, "autoRelease", true)), Map.class);
        assertThat(pol.getStatusCode()).isEqualTo(HttpStatus.OK);
        hours(c, 1);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("HIVAB", hiv)));
        consent(c, s);
        release(c, s, Map.of("HIVAB", "0.5"));
        Map<String, Object> r = report(c, s, 1);
        assertThat(r).containsEntry("status", "withheld").containsEntry("sensitive", true);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_reports SET due_at = now() - interval '1 day' WHERE tenant_id = ?", c.t().id()));
        timer.runOnce();
        assertThat(report(c, s, 1)).as("timer must skip sensitive").containsEntry("status", "withheld");
        assertThat(links(c, report(c, s, 1))).isZero();
        ResponseEntity<Map> rel = release(c.owner(), r.get("id"));
        assertThat(rel.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(report(c, s, 1)).containsEntry("status", "released").containsEntry("release_mode", "doctor");
    }

    // T49-02 sensitive plus auto is refused
    @Test
    void sensitiveAndAutoTogetherIsRefused() {
        Clinic c = clinic();
        String t = test(c, "NA", "135", "145", null);
        assertThat(exchange("/v1/lab/tests/" + t + "/release-policy", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("sensitive", true, "autoRelease", true)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/lab/tests/" + UUID.randomUUID() + "/release-policy", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("sensitive", true, "autoRelease", false)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/tests/" + t + "/release-policy", HttpMethod.PUT, authedJsonBody(c.tech(), Map.of("sensitive", false, "autoRelease", true)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // T49-03 timer boundary: not due one minute early, released once due, and only once
    @Test
    void theTimerReleasesOnlyOnceDue() {
        Clinic c = clinic();
        String t = test(c, "NA", "135", "145", null);
        policy(c, t, false, false);
        hours(c, 1);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("NA", t)));
        consent(c, s);
        release(c, s, Map.of("NA", "140"));
        assertThat(report(c, s, 1)).containsEntry("status", "withheld");
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_reports SET due_at = now() + interval '1 minute' WHERE tenant_id = ?", c.t().id()));
        assertThat(timer.runOnce()).isZero();
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_reports SET due_at = now() - interval '1 second' WHERE tenant_id = ?", c.t().id()));
        timer.runOnce();
        Map<String, Object> r = report(c, s, 1);
        assertThat(r).containsEntry("status", "released").containsEntry("release_mode", "timer");
        assertThat(timer.runOnce()).isZero();
        assertThat(links(c, r)).isEqualTo(1);
        assertThat(release(c.owner(), r.get("id")).getStatusCode()).as("replay of release").isEqualTo(HttpStatus.CONFLICT);
    }

    // T49-04 who may see, release, acknowledge: only the ordering doctor or a lab:release holder; others get a uniform 404 / 403
    @Test
    void onlyTheOrderingDoctorOrAReleaserTouchesAReport() {
        Clinic c = clinic();
        String t = test(c, "NA", "135", "145", null);
        policy(c, t, false, false);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("NA", t)));
        release(c, s, Map.of("NA", "140"));
        String id = report(c, s, 1).get("id").toString();
        assertThat(inbox(c.doctor())).as("another doctor's inbox").isEmpty();
        assertThat(exchange("/v1/lab/reports/" + id + "/ack", HttpMethod.POST, authedJsonBody(c.doctor(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(release(c.doctor(), id).getStatusCode()).as("lab:order but not the ordering doctor").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(release(c.tech(), id).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/reports/" + id + "/pdf", HttpMethod.GET, authed(c.tech()), byte[].class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/reports/withheld", HttpMethod.GET, authed(c.tech()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/reports/withheld", HttpMethod.GET, authed(c.doctor()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/reports/" + id + "/pdf", HttpMethod.GET, authed(c.pathologist()), byte[].class).getStatusCode()).as("lab:release holder").isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/lab/reports/inbox", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        String noLab = staff(c.t(), "NoLab", new ModuleGrant("lab", false, false, false, false, false, false, false), null);
        assertThat(exchange("/v1/lab/reports/inbox", HttpMethod.GET, authed(noLab), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/reports/" + UUID.randomUUID() + "/pdf", HttpMethod.GET, authed(c.owner()), byte[].class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/reports/not-a-uuid/pdf", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode().is4xxClientError()).isTrue();
    }

    // T49-05 settings validation and permission
    @Test
    void autoReleaseHoursAreBounded() {
        Clinic c = clinic();
        for (int h : new int[]{0, -1, 169, 100000}) {
            Map<String, Object> body = new HashMap<>();
            body.put("autoReleaseHours", h);
            assertThat(exchange("/v1/lab/reports/settings", HttpMethod.PUT, authedJsonBody(c.owner(), body), Map.class).getStatusCode()).as("hours %d", h).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        hours(c, 168);
        hours(c, 1);
        hours(c, null);
        Map<String, Object> body = new HashMap<>();
        body.put("autoReleaseHours", 5);
        assertThat(exchange("/v1/lab/reports/settings", HttpMethod.PUT, authedJsonBody(c.tech(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/reports/settings", HttpMethod.GET, authed(c.doctor()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // T49-06 an amendment of a report the patient never received stays withheld and the superseded version cannot be released
    @Test
    void anAmendmentOfAWithheldReportStaysWithheldAndTheOldVersionCannotBeReleased() {
        Clinic c = clinic();
        String k = test(c, "K", "3.5", "5.1", null);
        policy(c, k, false, false);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", k)));
        consent(c, s);
        String rid = enter(c.tech(), s, Map.of("K", "4.0")).get("K");
        assertThat(validate(c.pathologist(), s, List.of(rid), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> v1 = report(c, s, 1);
        assertThat(amend(c.pathologist(), rid, "4.4", "typo").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(report(c, s, 1)).containsEntry("status", "superseded");
        Map<String, Object> v2 = report(c, s, 2);
        assertThat(v2).containsEntry("status", "withheld");
        assertThat(links(c, v2)).isZero();
        ResponseEntity<Map> old = release(c.owner(), v1.get("id"));
        assertThat(old.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(old)).endsWith("/report-not-withheld");
        assertThat(release(c.owner(), v2.get("id")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(inbox(c.owner())).extracting(i -> i.get("id")).doesNotContain(v1.get("id").toString());
    }

    // T49-07 the stored PDF is verified against its hash: a tampered row is refused, not served
    @Test
    void aPdfWhoseHashNoLongerMatchesIsNotServed() {
        Clinic c = clinic();
        String t = test(c, "NA", "135", "145", null);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("NA", t)));
        release(c, s, Map.of("NA", "140"));
        String id = report(c, s, 1).get("id").toString();
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_reports SET pdf_sha256 = repeat('0', 64) WHERE tenant_id = ? AND id = ?::uuid", c.t().id(), id));
        ResponseEntity<byte[]> r = exchange("/v1/lab/reports/" + id + "/pdf", HttpMethod.GET, authed(c.owner()), byte[].class);
        assertThat(r.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(r.getStatusCode().is5xxServerError() || r.getStatusCode().value() == 409 || r.getStatusCode().value() == 422).isTrue();
    }

    // T49-08 the patient link: the message carries a link only, no name, value or ids; the link expires; the PDF row is the patient's
    @Test
    void thePatientMessageCarriesOnlyALinkWithNoPhi() {
        Clinic c = clinic();
        String t = test(c, "NA", "135", "145", null);
        policy(c, t, false, true);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("NA", t)));
        consent(c, s);
        release(c, s, Map.of("NA", "190"));
        Map<String, Object> r = report(c, s, 1);
        UUID req = one(c, "SELECT id FROM notification_requests WHERE tenant_id = ? AND subject_id = ?::uuid", UUID.class, c.t().id(), String.valueOf(r.get("link_id")));
        String joined = String.join("|", notificationService.claim(req).params());
        String patient = patientOf(c, s);
        assertThat(joined).doesNotContain("Validation Person").doesNotContain("190").doesNotContain(patient).doesNotContain(String.valueOf(r.get("verify_code")));
        assertThat(one(c, "SELECT count(*) FROM secure_links WHERE id = ?::uuid AND expires_at > now() AND expires_at < now() + interval '400 days'", Integer.class, String.valueOf(r.get("link_id")))).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action LIKE 'lab.report%' AND (after::text LIKE '%Validation Person%' OR after::text LIKE '%190%')", Integer.class, c.t().id()))
                .as("audit rows carry no name or value").isZero();
    }

    // T49-09 another clinic cannot touch the report in any way
    @Test
    void anotherClinicCannotAckListOrReleaseTheReport() {
        Clinic a = clinic(), b = clinic();
        String t = test(a, "NA", "135", "145", null);
        policy(a, t, false, false);
        Sample s = sample(a, new LinkedHashMap<>(Map.of("NA", t)));
        release(a, s, Map.of("NA", "140"));
        String id = report(a, s, 1).get("id").toString();
        assertThat(exchange("/v1/lab/reports/" + id + "/ack", HttpMethod.POST, authedJsonBody(b.owner(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(release(b.pathologist(), id).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/reports/withheld", HttpMethod.GET, authed(b.pathologist()), List.class).getBody()).isEqualTo(List.of());
        assertThat(report(a, s, 1)).containsEntry("status", "withheld");
    }
}

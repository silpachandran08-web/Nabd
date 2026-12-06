package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
class Phl049LabReportApiTest extends ApiTestBase {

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
        SeededStaff s = seedStaff(t, seedRole(t.id(), role, true, grants), role.toLowerCase() + SEQ.incrementAndGet() + "@p49.test", phone(), false);
        if (idOut != null) idOut[0] = s.id();
        return loginAndGetAccessToken(s);
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@p49.test", phone(), false);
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
        return one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND subject_id = ?::uuid", Integer.class, c.t().id(), String.valueOf(report.get("link_id")));
    }

    private List<Map<String, Object>> inbox(String token) {
        return (List<Map<String, Object>>) exchange("/v1/lab/reports/inbox", HttpMethod.GET, authed(token), Map.class).getBody().get("items");
    }

    private static String text(byte[] pdf) {
        return new String(pdf, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    // ---- AC1 + AC4: an auto-release test reaches the patient at validation; the PDF carries ranges, flags, method, times, signer and QR ----
    @Test
    void anAutoReleaseTestReachesTheDoctorAndThePatientAtOnce() {
        Clinic c = clinic();
        String na = test(c, "NA", "135", "145", null);
        policy(c, na, false, true);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("NA", na)));
        consent(c, s);
        release(c, s, Map.of("NA", "150"));

        Map<String, Object> r = report(c, s, 1);
        assertThat(r).containsEntry("status", "released").containsEntry("release_mode", "auto").containsEntry("patient_notice", "sent").containsEntry("sensitive", false);
        assertThat(links(c, r)).isEqualTo(1);
        assertThat(one(c, "SELECT f.purpose FROM secure_links l JOIN file_objects f ON f.id = l.document_id WHERE l.id = ?::uuid", String.class, String.valueOf(r.get("link_id"))))
                .isEqualTo("lab_report");
        List<Map<String, Object>> items = inbox(c.owner());
        assertThat(items).anyMatch(i -> r.get("id").toString().equals(i.get("id")) && Boolean.FALSE.equals(i.get("acknowledged")));
        assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.report.released.v1' AND envelope->'data'->>'reportId' = ?",
                Integer.class, c.t().id(), r.get("id").toString())).isEqualTo(1);

        ResponseEntity<byte[]> pdf = exchange("/v1/lab/reports/" + r.get("id") + "/pdf", HttpMethod.GET, authed(c.owner()), byte[].class);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        String t = text(pdf.getBody());
        assertThat(t).startsWith("%PDF").contains("135 - 145").contains("HIGH").contains("mmol/L").contains("collected").contains("received").contains("Reported:")
                .contains("signed electronically").contains("Scan to verify").contains("/lab/verify/" + r.get("verify_code"));
        assertThat(exchange("/v1/lab/reports/" + r.get("id") + "/pdf", HttpMethod.GET, authed(c.doctor()), byte[].class).getStatusCode()).as("not the ordering doctor").isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- AC2: doctor-first holds the report until the doctor releases (or the timer passes); the patient is not messaged before ----
    @Test
    void aDoctorFirstReportWaitsForTheDoctorsRelease() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("NA", test(c, "NA", "135", "145", null))));
        consent(c, s);
        release(c, s, Map.of("NA", "140"));

        Map<String, Object> r = report(c, s, 1);
        assertThat(r).containsEntry("status", "withheld").containsEntry("link_id", null);
        assertThat(inbox(c.owner())).anyMatch(i -> r.get("id").toString().equals(i.get("id")));
        assertThat(inbox(c.doctor())).as("another doctor's inbox").isEmpty();
        String id = r.get("id").toString();
        assertThat(exchange("/v1/lab/reports/" + id + "/release", HttpMethod.POST, authedJsonBody(c.doctor(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/reports/" + id + "/ack", HttpMethod.POST, authedJsonBody(c.owner(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(((Number) exchange("/v1/lab/reports/inbox?unread=true", HttpMethod.GET, authed(c.owner()), Map.class).getBody().get("unread")).intValue()).isZero();

        ResponseEntity<Map> rel = exchange("/v1/lab/reports/" + id + "/release", HttpMethod.POST, authedJsonBody(c.owner(), Map.of()), Map.class);
        assertThat(rel.getStatusCode()).as("%s", rel.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(rel.getBody()).containsEntry("status", "released").containsEntry("notice", "sent");
        assertThat(report(c, s, 1)).containsEntry("release_mode", "doctor");
        assertThat(exchange("/v1/lab/reports/" + id + "/release", HttpMethod.POST, authedJsonBody(c.owner(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void theTenantTimerReleasesAWithheldReportButNeverASensitiveOne() {
        Clinic c = clinic();
        hours(c, 2);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("NA", test(c, "NA", "135", "145", null))));
        consent(c, s);
        release(c, s, Map.of("NA", "140"));
        Sample hiv = sample(c, new LinkedHashMap<>(Map.of("HIV", test(c, "HIV", "0", "1", null))));
        consent(c, hiv);
        release(c, hiv, Map.of("HIV", "0.5"));
        assertThat(report(c, s, 1)).containsEntry("status", "withheld");
        assertThat(report(c, hiv, 1)).containsEntry("sensitive", true).containsEntry("due_at", null);

        timer.runOnce();
        assertThat(report(c, s, 1)).as("not due yet").containsEntry("status", "withheld");
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_reports SET due_at = now() - interval '1 minute' WHERE tenant_id = ?", c.t().id()));
        timer.runOnce();
        assertThat(report(c, s, 1)).containsEntry("status", "released").containsEntry("release_mode", "timer");
        assertThat(report(c, hiv, 1)).as("HIV is a person's decision").containsEntry("status", "withheld");
    }

    // ---- AC3: HIV is never auto-released, whatever the catalogue says; the policy refuses the combination ----
    @Test
    void anHivTestIsNeverAutoReleased() {
        Clinic c = clinic();
        String hivTest = test(c, "HIV", "0", "1", null);
        ResponseEntity<Map> both = exchange("/v1/lab/tests/" + hivTest + "/release-policy", HttpMethod.PUT,
                authedJsonBody(c.owner(), Map.of("sensitive", true, "autoRelease", true)), Map.class);
        assertThat(both.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        policy(c, hivTest, false, true); // the catalogue forgot the sensitive flag: the name backstop still holds
        Sample s = sample(c, new LinkedHashMap<>(Map.of("HIV", hivTest)));
        consent(c, s);
        release(c, s, Map.of("HIV", "0.5"));
        assertThat(report(c, s, 1)).containsEntry("status", "withheld").containsEntry("sensitive", true);
        ResponseEntity<Map> rel = exchange("/v1/lab/reports/" + report(c, s, 1).get("id") + "/release", HttpMethod.POST, authedJsonBody(c.owner(), Map.of()), Map.class);
        assertThat(rel.getBody()).containsEntry("status", "released");
        assertThat(report(c, s, 1)).containsEntry("release_mode", "doctor");
    }

    // ---- consent gate: no messaging consent means the link exists but the patient is not messaged ----
    @Test
    void withoutMessagingConsentThePatientIsNotMessaged() {
        Clinic c = clinic();
        String na = test(c, "NA", "135", "145", null);
        policy(c, na, false, true);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("NA", na)));
        release(c, s, Map.of("NA", "140"));
        assertThat(report(c, s, 1)).containsEntry("status", "released").containsEntry("patient_notice", "blocked");
        assertThat(one(c, "SELECT status FROM notification_requests WHERE tenant_id = ? AND subject_id = ?::uuid", String.class, c.t().id(), String.valueOf(report(c, s, 1).get("link_id"))))
                .isEqualTo("blocked");
    }

    // ---- AC5: an amendment makes version 2: old PDF superseded and its link ended, the patient and the doctor get the update ----
    @Test
    void anAmendedResultSupersedesTheOldReportAndNotifiesAgain() {
        Clinic c = clinic();
        String k = test(c, "K", "3.5", "5.1", "6.5");
        policy(c, k, false, true);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", k)));
        consent(c, s);
        String rid = enter(c.tech(), s, Map.of("K", "6.6")).get("K");
        assertThat(validate(c.pathologist(), s, List.of(rid), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> v1 = report(c, s, 1);
        assertThat(v1).containsEntry("status", "released").containsEntry("critical", true);

        assertThat(amend(c.pathologist(), rid, "4.6", "haemolysed sample").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(report(c, s, 1)).containsEntry("status", "superseded");
        Map<String, Object> v2 = report(c, s, 2);
        assertThat(v2).containsEntry("status", "released").containsEntry("release_mode", "amended").containsEntry("patient_notice", "sent");
        assertThat(one(c, "SELECT count(*) FROM secure_links WHERE id = ?::uuid AND expires_at <= now()", Integer.class, String.valueOf(v1.get("link_id")))).as("old link ended").isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM secure_links WHERE id = ?::uuid AND expires_at > now()", Integer.class, String.valueOf(v2.get("link_id")))).isEqualTo(1);
        List<Map<String, Object>> items = inbox(c.owner());
        assertThat(items).noneMatch(i -> v1.get("id").toString().equals(i.get("id")));
        assertThat(items).anyMatch(i -> v2.get("id").toString().equals(i.get("id")) && Boolean.TRUE.equals(i.get("updated")));
        String t = text(exchange("/v1/lab/reports/" + v2.get("id") + "/pdf", HttpMethod.GET, authed(c.owner()), byte[].class).getBody());
        assertThat(t).contains("UPDATED REPORT").contains("4.6");
    }

    // ---- isolation: another clinic's doctor sees nothing; the table is under RLS ----
    @Test
    void anotherClinicSeesNoReports() {
        Clinic a = clinic(), b = clinic();
        Sample s = sample(a, new LinkedHashMap<>(Map.of("NA", test(a, "NA", "135", "145", null))));
        release(a, s, Map.of("NA", "140"));
        String id = report(a, s, 1).get("id").toString();
        assertThat(inbox(b.owner())).isEmpty();
        assertThat(exchange("/v1/lab/reports/" + id + "/pdf", HttpMethod.GET, authed(b.owner()), byte[].class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/reports/" + id + "/release", HttpMethod.POST, authedJsonBody(b.owner(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(one(b, "SELECT count(*) FROM lab_reports WHERE tenant_id = ?", Integer.class, a.t().id())).isZero();
    }

    // ---- the QR's public verify: no sign-in, genuine + version, superseded after an amendment, nothing about the patient ----
    @Test
    void thePublicVerifyAnswersForTheQrCodeAndSaysWhenItWasReplaced() {
        Clinic c = clinic();
        String k = test(c, "K", "3.5", "5.1", "6.5");
        policy(c, k, false, true);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", k)));
        consent(c, s);
        String rid = enter(c.tech(), s, Map.of("K", "6.6")).get("K");
        assertThat(validate(c.pathologist(), s, List.of(rid), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
        String code1 = String.valueOf(report(c, s, 1).get("verify_code"));
        String pdf = text(exchange("/v1/lab/reports/" + report(c, s, 1).get("id") + "/pdf", HttpMethod.GET, authed(c.owner()), byte[].class).getBody());
        assertThat(pdf).contains("/lab/verify/" + code1.substring(0, 8)).isNotNull();

        ResponseEntity<Map> v = exchange("/v1/public/lab/verify/" + code1, HttpMethod.GET, org.springframework.http.HttpEntity.EMPTY, Map.class);
        assertThat(v.getStatusCode()).as("%s", v.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(v.getBody()).containsEntry("version", 1).containsEntry("superseded", false).containsEntry("latestVersion", 1)
                .containsEntry("pdfSha256", report(c, s, 1).get("pdf_sha256")).containsKeys("clinicName", "issuedAt");
        assertThat(v.getBody().keySet()).as("no patient, test or value").doesNotContain("patientId", "patientName", "results", "orderId");

        assertThat(amend(c.pathologist(), rid, "4.6", "haemolysed sample").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> old = exchange("/v1/public/lab/verify/" + code1, HttpMethod.GET, org.springframework.http.HttpEntity.EMPTY, Map.class);
        assertThat(old.getBody()).containsEntry("version", 1).containsEntry("superseded", true).containsEntry("latestVersion", 2);

        for (String bad : List.of("x", "0".repeat(32), "G".repeat(32), code1.toUpperCase())) {
            assertThat(exchange("/v1/public/lab/verify/" + bad, HttpMethod.GET, org.springframework.http.HttpEntity.EMPTY, Map.class).getStatusCode()).as(bad).isEqualTo(HttpStatus.NOT_FOUND);
        }
    }
}

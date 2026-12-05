package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PHL-058: a released report reaches the referring doctor only when the patient agreed at registration and the lab switched sharing on for
 * that doctor; the link is hashed, counted, ended by an amendment; the referrals report totals orders, tests and revenue per doctor.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl058LabReferralApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 700_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    private record Clinic(SeededTenant t, String owner, String tech, String pathologist, String reader) {
    }

    private String phone() {
        return "+9196" + (10000000 + SEQ.incrementAndGet());
    }

    private String staff(SeededTenant t, String role, ModuleGrant lab) {
        ModuleGrant[] grants = Arrays.stream(MODULES).map(m -> "lab".equals(m) ? lab : fullGrant(m)).toArray(ModuleGrant[]::new);
        return loginAndGetAccessToken(seedStaff(t, seedRole(t.id(), role, true, grants), role.toLowerCase() + SEQ.incrementAndGet() + "@p58.test", phone(), false));
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        String owner = loginAndGetAccessToken(seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@p58.test", phone(), false));
        String tech = staff(t, "Technician", new ModuleGrant("lab", true, false, true, false, false, false, false));
        String path = staff(t, "Pathologist", new ModuleGrant("lab", true, false, false, false, true, false, false));
        String reader = staff(t, "Reader", new ModuleGrant("lab", true, false, true, false, false, false, false)); // lab view/edit, no export
        inTenantTx(t.id(), () -> {
            jdbc.update("""
                    INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                    VALUES (?, 'secure_link', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, a secure message is ready: {{2}}', 2, 'approved')""",
                    t.id(), "m_" + UUID.randomUUID().toString().substring(0, 8));
            return jdbc.update("""
                    INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                    VALUES (?, 'lab_referrer_report', ?, 'en', 'UTILITY', 'Clinic', 'A report is ready: {{1}}', 1, 'approved')""",
                    t.id(), "m_" + UUID.randomUUID().toString().substring(0, 8));
        });
        return new Clinic(t, owner, tech, path, reader);
    }

    private String test(Clinic c, String code, double price) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("code", code + SEQ.incrementAndGet(),
                "name", "Test " + code, "sampleType", "serum", "container", "sst_gold", "volumeMl", 3, "unit", "mmol/L", "tatMinutes", 240, "price", price)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("id");
        Map<String, Object> band = new HashMap<>(Map.of("sex", "any", "ageMinDays", 0, "low", new BigDecimal("135"), "high", new BigDecimal("145")));
        assertThat(exchange("/v1/lab/tests/" + id + "/ranges", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("ranges", List.of(band))), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/lab/tests/" + id + "/release-policy", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("sensitive", false, "autoRelease", true)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return id;
    }

    private String patient(Clinic c) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("name", "Referral Person" + SEQ.incrementAndGet(),
                "phone", phone(), "dob", java.time.LocalDate.of(1970, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "male")), Map.class);
        assertThat(p.getStatusCode().is2xxSuccessful()).as("%s", p.getBody()).isTrue();
        String id = (String) p.getBody().get("id");
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?, ?::uuid, 'messaging')", c.t().id(), id));
        return id;
    }

    private record Placed(String orderId, String referrerId, String resultId) {
    }

    /** A walk-in referred by "Dr Rao" (shared per the flag), collected, resulted and validated: auto-released to the patient. */
    private Placed released(Clinic c, String testId, Boolean share, String referrerName) {
        Map<String, Object> body = new HashMap<>(Map.of("patientId", patient(c), "items", List.of(Map.of("testId", testId)),
                "referrer", Map.of("name", referrerName)));
        if (share != null) body.put("shareWithReferrer", share);
        ResponseEntity<Map> w = exchange("/v1/lab/walk-ins", HttpMethod.POST, authedJsonBody(c.owner(), body), Map.class);
        assertThat(w.getStatusCode()).as("%s", w.getBody()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) w.getBody().get("orderId");
        String item = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT id::text FROM lab_order_items WHERE order_id = ?::uuid", String.class, orderId));
        ResponseEntity<Map> col = exchange("/v1/lab/orders/" + orderId + "/collections", HttpMethod.POST, authedJsonBody(c.owner(), Map.of(
                "identityCheck", Map.of("method", "name_dob"), "collectedAt", "2026-11-24T10:00:00Z",
                "containers", List.of(Map.of("container", "SST", "testItemIds", List.of(item))))), Map.class);
        assertThat(col.getStatusCode()).as("%s", col.getBody()).isEqualTo(HttpStatus.CREATED);
        String sample = (String) ((List<Map<String, Object>>) col.getBody().get("samples")).get(0).get("sampleId");
        ResponseEntity<Map> res = exchange("/v1/lab/samples/" + sample + "/results", HttpMethod.PUT, authedJsonBody(c.tech(), Map.of("results",
                List.of(Map.of("orderItemId", item, "value", new BigDecimal("150"))))), Map.class);
        assertThat(res.getStatusCode()).as("%s", res.getBody()).isEqualTo(HttpStatus.OK);
        String rid = (String) ((List<Map<String, Object>>) res.getBody().get("results")).get(0).get("id");
        assertThat(exchange("/v1/lab/samples/" + sample + "/validation", HttpMethod.POST, authedJsonBody(c.pathologist(), Map.of("resultIds", List.of(rid), "pin", STAFF_PIN)),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Placed(orderId, (String) w.getBody().get("referringDoctorId"), rid);
    }

    private ResponseEntity<Map> sharing(String token, String doctorId, boolean on, String email, String phone) {
        Map<String, Object> b = new HashMap<>();
        b.put("shareReports", on);
        if (email != null) b.put("email", email);
        if (phone != null) b.put("phone", phone);
        return exchange("/v1/lab/referring-doctors/" + doctorId + "/sharing", HttpMethod.PUT, authedJsonBody(token, b), Map.class);
    }

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }

    /** The share's token is only ever hashed; the test plants a known one to open the public link. */
    private String plantToken(Clinic c, String orderId, String token) {
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_referrer_shares SET token_hash = ? WHERE order_id = ?::uuid AND revoked_at IS NULL", OpaqueTokens.sha256Hex(token), orderId));
        return "/v1/public/lab/referrer-reports/" + c.t().id() + "." + token + "/pdf";
    }

    // ---- AC1 + AC2: consent gating; the link reaches Dr R only when the patient agreed and the lab switched sharing on ----
    @Test
    void theReportReachesTheReferrerOnlyWithConsentAndSharingOn() {
        Clinic c = clinic();
        String na = test(c, "NA", 100);
        // first order only creates Dr Rao, so sharing can be configured before the next release
        Placed first = released(c, na, null, "Dr Rao");
        assertThat(one(c, "SELECT count(*) FROM lab_referrer_shares WHERE tenant_id = ?", Integer.class, c.t().id())).as("sharing off by default").isZero();
        assertThat(sharing(c.owner(), first.referrerId(), true, null, null).getStatusCode()).as("on with no contact").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(sharing(c.owner(), first.referrerId(), true, null, phone()).getStatusCode()).isEqualTo(HttpStatus.OK);

        Placed declined = released(c, na, false, "Dr Rao"); // the patient did not agree
        assertThat(one(c, "SELECT count(*) FROM lab_referrer_shares WHERE order_id = ?::uuid", Integer.class, declined.orderId())).isZero();
        assertThat(one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'lab_referrer_report'", Integer.class, c.t().id())).isZero();
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.referrer_report_not_shared'", Integer.class, c.t().id())).isEqualTo(1);

        Placed agreed = released(c, na, true, "Dr Rao");
        assertThat(one(c, "SELECT channel FROM lab_referrer_shares WHERE order_id = ?::uuid", String.class, agreed.orderId())).isEqualTo("whatsapp");
        assertThat(one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'lab_referrer_report'", Integer.class, c.t().id())).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.referrer_report_shared'", Integer.class, c.t().id())).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM lab_reports WHERE order_id = ?::uuid AND status = 'released'", Integer.class, agreed.orderId())).as("patient still got it").isEqualTo(1);
    }

    // ---- the link: opens the PDF, counts the open, same 404 for anything else; no email -> email channel ----
    @Test
    void theLinkOpensTheReportAndIsCounted() {
        Clinic c = clinic();
        String na = test(c, "NA", 100);
        Placed first = released(c, na, null, "Dr Iyer");
        assertThat(sharing(c.owner(), first.referrerId(), true, "dr.iyer@example.test", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        Placed p = released(c, na, true, "Dr Iyer");
        assertThat(one(c, "SELECT channel FROM lab_referrer_shares WHERE order_id = ?::uuid", String.class, p.orderId())).isEqualTo("email");

        String url = plantToken(c, p.orderId(), "tok-" + UUID.randomUUID());
        ResponseEntity<byte[]> pdf = exchange(url, HttpMethod.GET, HttpEntity.EMPTY, byte[].class);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(new String(pdf.getBody(), java.nio.charset.StandardCharsets.ISO_8859_1)).startsWith("%PDF");
        assertThat(exchange(url, HttpMethod.GET, HttpEntity.EMPTY, byte[].class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(one(c, "SELECT open_count FROM lab_referrer_shares WHERE order_id = ?::uuid", Integer.class, p.orderId())).isEqualTo(2);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.referrer_report_opened'", Integer.class, c.t().id())).isEqualTo(2);

        for (String bad : List.of("x", c.t().id() + ".nope", UUID.randomUUID() + ".nope", c.t().id() + "." + "a".repeat(120))) {
            assertThat(exchange("/v1/public/lab/referrer-reports/" + bad + "/pdf", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).as(bad).isEqualTo(HttpStatus.NOT_FOUND);
        }
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_referrer_shares SET expires_at = now() - interval '1 minute' WHERE order_id = ?::uuid", p.orderId()));
        assertThat(exchange(url, HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).as("expired").isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- an amendment ends the doctor's old link and sends the new version ----
    @Test
    void anAmendmentEndsTheOldLinkAndSharesTheNewVersion() {
        Clinic c = clinic();
        String na = test(c, "NA", 100);
        Placed first = released(c, na, null, "Dr Menon");
        assertThat(sharing(c.owner(), first.referrerId(), true, null, phone()).getStatusCode()).isEqualTo(HttpStatus.OK);
        Placed p = released(c, na, true, "Dr Menon");
        String url = plantToken(c, p.orderId(), "tok-" + UUID.randomUUID());
        assertThat(exchange(url, HttpMethod.GET, HttpEntity.EMPTY, byte[].class).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> am = exchange("/v1/lab/results/" + p.resultId() + "/amendments", HttpMethod.POST, authedJsonBody(c.pathologist(),
                Map.of("value", new BigDecimal("140"), "reason", "recheck", "pin", STAFF_PIN)), Map.class);
        assertThat(am.getStatusCode()).as("%s", am.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(exchange(url, HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).as("old link ended").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(one(c, "SELECT count(*) FROM lab_referrer_shares WHERE order_id = ?::uuid", Integer.class, p.orderId())).isEqualTo(2);
        assertThat(one(c, "SELECT count(*) FROM lab_referrer_shares WHERE order_id = ?::uuid AND revoked_at IS NULL", Integer.class, p.orderId())).isEqualTo(1);
    }

    // ---- AC3: the referrals report ----
    @Test
    void theReferralsReportListsEachDoctorWithOrdersTestsAndRevenue() {
        Clinic c = clinic();
        String a = test(c, "A", 100), b = test(c, "B", 250.50);
        released(c, a, null, "Dr Rao");
        released(c, a, null, "Dr. Rao"); // the same doctor typed differently
        released(c, b, null, "Dr Iyer");
        ResponseEntity<Map> r = exchange("/v1/reports/lab/referrals", HttpMethod.GET, authed(c.owner()), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) r.getBody().get("rows");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("name", "Dr Iyer").containsEntry("orders", 1).containsEntry("tests", 1);
        assertThat(new BigDecimal(String.valueOf(rows.get(0).get("revenue")))).isEqualByComparingTo("250.50");
        assertThat(rows.get(1)).containsEntry("orders", 2).containsEntry("tests", 2);
        assertThat(new BigDecimal(String.valueOf(rows.get(1).get("revenue")))).isEqualByComparingTo("200");
        assertThat(r.getBody()).containsEntry("totalOrders", 3).containsEntry("totalTests", 3);
        assertThat(new BigDecimal(String.valueOf(r.getBody().get("totalRevenue")))).isEqualByComparingTo("450.50");

        List<Map<String, Object>> none = (List<Map<String, Object>>) exchange("/v1/reports/lab/referrals?from=2020-01-01&to=2020-01-31", HttpMethod.GET, authed(c.owner()), Map.class)
                .getBody().get("rows");
        assertThat(none).isEmpty();
        assertThat(exchange("/v1/reports/lab/referrals?from=2020-01-01&to=2023-01-31", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ---- permission and tenant isolation ----
    @Test
    void onlyAnExportHolderSeesTheReportOrSetsSharingAndAnotherClinicSeesNothing() {
        Clinic c = clinic();
        Clinic other = clinic();
        String a = test(c, "A", 100);
        Placed p = released(c, a, null, "Dr Rao");
        assertThat(exchange("/v1/reports/lab/referrals", HttpMethod.GET, authed(c.reader()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(sharing(c.reader(), p.referrerId(), true, null, phone()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(((List) exchange("/v1/reports/lab/referrals", HttpMethod.GET, authed(other.owner()), Map.class).getBody().get("rows"))).isEmpty();
        assertThat(sharing(other.owner(), p.referrerId(), true, null, phone()).getStatusCode()).as("not their doctor").isEqualTo(HttpStatus.NOT_FOUND);
    }
}

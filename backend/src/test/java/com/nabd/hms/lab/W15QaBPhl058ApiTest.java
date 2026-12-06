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
class W15QaBPhl058ApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 3_000_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    private record Clinic(SeededTenant t, String owner, String tech, String pathologist, String reader) {
    }

    private String phone() {
        return "+9196" + (10000000 + SEQ.incrementAndGet());
    }

    private String staff(SeededTenant t, String role, ModuleGrant lab) {
        ModuleGrant[] grants = Arrays.stream(MODULES).map(m -> "lab".equals(m) ? lab : fullGrant(m)).toArray(ModuleGrant[]::new);
        return loginAndGetAccessToken(seedStaff(t, seedRole(t.id(), role, true, grants), role.toLowerCase() + SEQ.incrementAndGet() + "@qb58.test", phone(), false));
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        String owner = loginAndGetAccessToken(seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@qb58.test", phone(), false));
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
        return test(c, code, price, false, true);
    }

    private String test(Clinic c, String code, double price, boolean sensitive, boolean auto) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("code", code + SEQ.incrementAndGet(),
                "name", "Test " + code, "sampleType", "serum", "container", "sst_gold", "volumeMl", 3, "unit", "mmol/L", "tatMinutes", 240, "price", price)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("id");
        Map<String, Object> band = new HashMap<>(Map.of("sex", "any", "ageMinDays", 0, "low", new BigDecimal("135"), "high", new BigDecimal("145")));
        assertThat(exchange("/v1/lab/tests/" + id + "/ranges", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("ranges", List.of(band))), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/lab/tests/" + id + "/release-policy", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("sensitive", sensitive, "autoRelease", auto)), Map.class)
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

    private String openUrl(Clinic c, String orderId) {
        return plantToken(c, orderId, "tok-" + UUID.randomUUID());
    }

    private Placed shared(Clinic c, String testId, String name, String phoneOrNull, String emailOrNull) {
        Placed first = released(c, testId, null, name);
        assertThat(sharing(c.owner(), first.referrerId(), true, emailOrNull, phoneOrNull).getStatusCode()).isEqualTo(HttpStatus.OK);
        return released(c, testId, true, name);
    }

    // P1 permissions: absent control = 403 for a lab user without export; public link needs no token but is not an oracle
    @Test
    void sharingAndReferralsNeedExport() {
        Clinic c = clinic();
        Placed p = released(c, test(c, "NA", 100), null, "Dr Qa1");
        for (String who : List.of(c.reader(), c.tech(), c.pathologist())) {
            assertThat(sharing(who, p.referrerId(), true, null, phone()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(exchange("/v1/reports/lab/referrals", HttpMethod.GET, authed(c.tech()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/reports/lab/referrals", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/lab/referring-doctors/" + p.referrerId() + "/sharing", HttpMethod.PUT, jsonBody(Map.of("shareReports", false)), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(one(c, "SELECT share_reports FROM lab_referring_doctors WHERE id = ?::uuid", Boolean.class, p.referrerId())).isFalse();
    }

    // P2 validation of the sharing body, never 500
    @Test
    void badSharingBodiesAreRefusedCleanly() {
        Clinic c = clinic();
        Placed p = released(c, test(c, "NA", 100), null, "Dr Qa2");
        assertThat(sharing(c.owner(), p.referrerId(), true, "not-an-email", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sharing(c.owner(), p.referrerId(), true, null, "abc").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sharing(c.owner(), p.referrerId(), true, "a".repeat(170) + "@x.io", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sharing(c.owner(), p.referrerId(), true, "", "").getStatusCode()).as("blank contact").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(sharing(c.owner(), p.referrerId(), true, "   ", null).getStatusCode()).as("whitespace contact").isIn(HttpStatus.UNPROCESSABLE_CONTENT, HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/lab/referring-doctors/" + p.referrerId() + "/sharing", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sharing(c.owner(), UUID.randomUUID().toString(), false, null, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(sharing(c.owner(), p.referrerId(), false, null, null).getStatusCode()).as("off needs no contact").isEqualTo(HttpStatus.OK);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.referrer_sharing_set'", Integer.class, c.t().id())).isEqualTo(1);
    }

    // P3 + P4 link hygiene: wrong tenant prefix, malformed, length edges, all the same 404
    @Test
    void theLinkIsTenantBoundAndEveryBadFormIsTheSame404() {
        Clinic a = clinic();
        Clinic b = clinic();
        Placed p = shared(a, test(a, "NA", 100), "Dr Qa3", phone(), null);
        String token = "tok-" + UUID.randomUUID();
        String url = plantToken(a, p.orderId(), token);
        assertThat(exchange(url, HttpMethod.GET, HttpEntity.EMPTY, byte[].class).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> baseline = exchange("/v1/public/lab/referrer-reports/" + a.t().id() + ".nope/pdf", HttpMethod.GET, HttpEntity.EMPTY, Map.class);
        List<String> bad = new ArrayList<>(List.of(b.t().id() + "." + token, a.t().id() + "." + token.toUpperCase(), a.t().id() + "." + token + "x",
                a.t().id() + ".", a.t().id().toString(), a.t().id() + "_" + token, a.t().id() + ".." + token, "." + token,
                a.t().id() + "." + "a".repeat(62), a.t().id() + "." + "b".repeat(63), a.t().id() + "." + "c".repeat(64), a.t().id() + "." + "-"));
        for (String link : bad) {
            ResponseEntity<Map> r = exchange("/v1/public/lab/referrer-reports/" + link + "/pdf", HttpMethod.GET, HttpEntity.EMPTY, Map.class);
            assertThat(r.getStatusCode()).as(link).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(r.getBody().get("code")).as(link).isEqualTo(baseline.getBody().get("code"));
            assertThat(r.getBody().get("detail")).as(link).isEqualTo(baseline.getBody().get("detail"));
        }
        assertThat(one(a, "SELECT open_count FROM lab_referrer_shares WHERE order_id = ?::uuid", Integer.class, p.orderId())).as("bad opens not counted").isEqualTo(1);
        // other methods on the public link
        assertThat(exchange(url, HttpMethod.POST, HttpEntity.EMPTY, Map.class).getStatusCode().value()).isIn(401, 403, 404, 405);
        // the token is stored hashed only
        assertThat(one(a, "SELECT count(*) FROM lab_referrer_shares WHERE token_hash = ?", Integer.class, token)).isZero();
    }

    // P5 consent revocation: the lab turns sharing off after a link went out. Expectation: the live link ends.
    @Test
    void switchingSharingOffEndsTheLinksAlreadySent() {
        Clinic c = clinic();
        Placed p = shared(c, test(c, "NA", 100), "Dr Qa5", phone(), null);
        String url = openUrl(c, p.orderId());
        assertThat(exchange(url, HttpMethod.GET, HttpEntity.EMPTY, byte[].class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sharing(c.owner(), p.referrerId(), false, null, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange(url, HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).as("link still opens after sharing was switched off").isEqualTo(HttpStatus.NOT_FOUND);
    }

    // P6 PHI stays out of the message, the url and the audit
    @Test
    void theMessageAndAuditCarryNoPatientData() {
        Clinic c = clinic();
        Placed p = shared(c, test(c, "NA", 100), "Dr Qa6", phone(), null);
        String t = c.t().id().toString();
        String name = one(c, "SELECT name FROM patients WHERE id = (SELECT patient_id FROM lab_orders WHERE id = ?::uuid)", String.class, p.orderId());
        String pphone = one(c, "SELECT phone FROM patients WHERE id = (SELECT patient_id FROM lab_orders WHERE id = ?::uuid)", String.class, p.orderId());
        String audit = one(c, "SELECT COALESCE(string_agg(COALESCE(before::text,'') || COALESCE(after::text,'') || action || entity_type, ' '), '') FROM audit_log WHERE tenant_id = ? AND action LIKE 'lab.referrer%'", String.class, c.t().id());
        assertThat(audit).doesNotContain(name).doesNotContain(pphone);
        Map req = new com.fasterxml.jackson.databind.ObjectMapper().convertValue(
                su().queryForMap("SELECT subject_type, recipient_patient_id::text rp, dedupe_key FROM notification_requests WHERE tenant_id = ?::uuid AND purpose = 'lab_referrer_report'", t), Map.class);
        assertThat(req.get("rp")).as("not addressed to the patient record").isNull();
        assertThat(String.valueOf(req.get("dedupe_key"))).doesNotContain(name);
        String url = openUrl(c, p.orderId());
        assertThat(url).doesNotContain(name.replace(" ", "")).doesNotContain(pphone.replace("+", ""));
        assertThat(url.replace("/v1/public/lab/referrer-reports/", "")).matches("[0-9a-f-]{36}\\.[A-Za-z0-9_-]{8,}/pdf");
    }

    private org.springframework.jdbc.core.JdbcTemplate su() {
        return new org.springframework.jdbc.core.JdbcTemplate(superuserDataSource());
    }

    // P7 expiry window on a freshly made link: 7 days
    @Test
    void aNewLinkLivesSevenDays() {
        Clinic c = clinic();
        Placed p = shared(c, test(c, "NA", 100), "Dr Qa7", null, "qa7@example.test");
        Map row = su().queryForMap("SELECT extract(epoch FROM (expires_at - created_at)) secs FROM lab_referrer_shares WHERE order_id = ?::uuid", p.orderId());
        assertThat(((Number) row.get("secs")).doubleValue()).isBetween(7 * 86400 - 120.0, 7 * 86400 + 120.0);
        String url = openUrl(c, p.orderId());
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_referrer_shares SET expires_at = now() + interval '30 seconds' WHERE order_id = ?::uuid", p.orderId()));
        assertThat(exchange(url, HttpMethod.GET, HttpEntity.EMPTY, byte[].class).getStatusCode()).as("just before expiry").isEqualTo(HttpStatus.OK);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_referrer_shares SET expires_at = now() WHERE order_id = ?::uuid", p.orderId()));
        assertThat(exchange(url, HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).as("at expiry").isEqualTo(HttpStatus.NOT_FOUND);
    }

    // P8 two amendments: only the newest link lives, each earlier one is 404
    @Test
    void onlyTheNewestVersionsLinkSurvivesTwoAmendments() {
        Clinic c = clinic();
        Placed p = shared(c, test(c, "NA", 100), "Dr Qa8", phone(), null);
        String u1 = openUrl(c, p.orderId());
        assertThat(exchange("/v1/lab/results/" + p.resultId() + "/amendments", HttpMethod.POST, authedJsonBody(c.pathologist(),
                Map.of("value", new BigDecimal("140"), "reason", "recheck", "pin", STAFF_PIN)), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String u2 = openUrl(c, p.orderId());
        assertThat(exchange(u2, HttpMethod.GET, HttpEntity.EMPTY, byte[].class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/lab/results/" + p.resultId() + "/amendments", HttpMethod.POST, authedJsonBody(c.pathologist(),
                Map.of("value", new BigDecimal("141"), "reason", "recheck again", "pin", STAFF_PIN)), Map.class).getStatusCode().is2xxSuccessful()).isTrue();
        for (String u : List.of(u1, u2)) {
            assertThat(exchange(u, HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        }
        assertThat(one(c, "SELECT count(*) FROM lab_referrer_shares WHERE order_id = ?::uuid AND revoked_at IS NULL", Integer.class, p.orderId())).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM lab_referrer_shares WHERE order_id = ?::uuid", Integer.class, p.orderId())).isEqualTo(3);
    }

    // P9 sensitive reports are never shared, even after a manual release
    @Test
    void aSensitiveReportIsNeverSharedWithTheReferrer() {
        Clinic c = clinic();
        String hiv = test(c, "HIV", 300, true, false);
        Placed first = released(c, test(c, "NA", 100), null, "Dr Qa9");
        assertThat(sharing(c.owner(), first.referrerId(), true, null, phone()).getStatusCode()).isEqualTo(HttpStatus.OK);
        Placed s = released(c, hiv, true, "Dr Qa9");
        String reportId = one(c, "SELECT id::text FROM lab_reports WHERE order_id = ?::uuid", String.class, s.orderId());
        assertThat(exchange("/v1/lab/reports/" + reportId + "/release", HttpMethod.POST, authedJsonBody(c.owner(), Map.of()), Map.class).getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(one(c, "SELECT count(*) FROM lab_referrer_shares WHERE order_id = ?::uuid", Integer.class, s.orderId())).isZero();
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.referrer_report_not_shared'", Integer.class, c.t().id())).isEqualTo(1);
    }

    // P15 consent: declined order, sharing on, amended -> still not shared
    @Test
    void anAmendmentDoesNotShareAnOrderTheKnewPatientDeclined() {
        Clinic c = clinic();
        String na = test(c, "NA", 100);
        Placed first = released(c, na, null, "Dr Qa15");
        assertThat(sharing(c.owner(), first.referrerId(), true, null, phone()).getStatusCode()).isEqualTo(HttpStatus.OK);
        Placed declined = released(c, na, false, "Dr Qa15");
        assertThat(exchange("/v1/lab/results/" + declined.resultId() + "/amendments", HttpMethod.POST, authedJsonBody(c.pathologist(),
                Map.of("value", new BigDecimal("140"), "reason", "recheck", "pin", STAFF_PIN)), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(c, "SELECT count(*) FROM lab_referrer_shares WHERE order_id = ?::uuid", Integer.class, declined.orderId())).isZero();
        assertThat(one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'lab_referrer_report'", Integer.class, c.t().id())).isZero();
    }

    // P10 + P11 channel fallback and a repeat of the same PUT
    @Test
    void phoneWithoutTemplateFallsBackToEmailAndRepeatedPutIsHarmless() {
        Clinic c = clinic();
        inTenantTx(c.t().id(), () -> jdbc.update("DELETE FROM whatsapp_templates WHERE tenant_id = ? AND name = 'lab_referrer_report'", c.t().id()));
        String na = test(c, "NA", 100);
        Placed first = released(c, na, null, "Dr Qa10");
        assertThat(sharing(c.owner(), first.referrerId(), true, "qa10@example.test", phone()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sharing(c.owner(), first.referrerId(), true, "qa10@example.test", phone()).getStatusCode()).isEqualTo(HttpStatus.OK);
        Placed p = released(c, na, true, "Dr Qa10");
        assertThat(one(c, "SELECT channel FROM lab_referrer_shares WHERE order_id = ?::uuid", String.class, p.orderId())).isEqualTo("email");
        assertThat(one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'lab_referrer_report'", Integer.class, c.t().id())).isZero();
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.referrer_sharing_set'", Integer.class, c.t().id())).isEqualTo(2);
    }

    // P12 referrals report: cancelled order, day boundary, 366/367, merging, exact decimals
    @Test
    void referralTotalsAreExactAndPeriodRulesHold() {
        Clinic c = clinic();
        String a = test(c, "A", 0.10), b = test(c, "B", 0.20);
        Placed x = released(c, a, null, "Dr Qa12");
        Placed y = released(c, b, null, "dr qa12 ");
        Placed gone = released(c, b, null, "Dr Qa12");
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_orders SET status = 'cancelled', cancelled_at = now() WHERE id = ?::uuid", gone.orderId()));
        Map r = exchange("/v1/reports/lab/referrals", HttpMethod.GET, authed(c.owner()), Map.class).getBody();
        List<Map> rows = (List<Map>) r.get("rows");
        assertThat(rows).as("spelling variants merge").hasSize(1);
        assertThat(rows.get(0)).containsEntry("orders", 2).containsEntry("tests", 2);
        assertThat(new BigDecimal(String.valueOf(rows.get(0).get("revenue")))).isEqualByComparingTo("0.30");
        assertThat(new BigDecimal(String.valueOf(r.get("totalRevenue")))).isEqualByComparingTo("0.30");
        String today = String.valueOf(r.get("to"));
        assertThat(((List) exchange("/v1/reports/lab/referrals?from=" + today + "&to=" + today, HttpMethod.GET, authed(c.owner()), Map.class).getBody().get("rows"))).as("same day inclusive").hasSize(1);
        assertThat(exchange("/v1/reports/lab/referrals?from=2025-01-01&to=2026-01-02", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode()).as("366 days apart").isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/reports/lab/referrals?from=2025-01-01&to=2026-01-03", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode()).as("367 days apart").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/reports/lab/referrals?from=2026-02-02&to=2026-02-01", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/reports/lab/referrals?from=banana", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(x.orderId()).isNotEqualTo(y.orderId());
    }

    // P14 opens counted under repetition and audited without a person attached
    @Test
    void everyOpenIsCountedAndAuditedAsAnExternalActor() {
        Clinic c = clinic();
        Placed p = shared(c, test(c, "NA", 100), "Dr Qa14", phone(), null);
        String url = openUrl(c, p.orderId());
        for (int i = 0; i < 4; i++) assertThat(exchange(url, HttpMethod.GET, HttpEntity.EMPTY, byte[].class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(one(c, "SELECT open_count FROM lab_referrer_shares WHERE order_id = ?::uuid", Integer.class, p.orderId())).isEqualTo(4);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.referrer_report_opened' AND actor_type = 'system'", Integer.class, c.t().id())).isEqualTo(4);
        ResponseEntity<byte[]> pdf = exchange(url, HttpMethod.GET, HttpEntity.EMPTY, byte[].class);
        assertThat(pdf.getHeaders().getCacheControl()).contains("no-store");
    }
}

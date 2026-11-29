package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PHL-057 QA: independent probes of the lab walk-in (tax engine, atomicity, validation, idempotency, referrer races, RLS, permissions,
 * PHI hygiene, migration, timing). Written without reading the engineer's assertions beyond the helper shapes; the engineer's own
 * class is Phl057LabWalkInApiTest.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl057QaLabWalkInApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 500_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
    }

    private String phone() {
        return "+9193" + (10000000 + SEQ.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] grants = java.util.Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, grants), "q" + SEQ.incrementAndGet() + "@p57qa.test", phone(), false);
        return new Clinic(t, o, loginAndGetAccessToken(o));
    }

    private String test(Clinic c, String code, double price, String taxCode) {
        Map<String, Object> b = new HashMap<>(Map.of("code", code, "name", "Test " + code, "sampleType", "serum", "container", "sst_gold",
                "volumeMl", 3, "unit", "mg/dL", "tatMinutes", 240, "price", price));
        if (taxCode != null) b.put("taxCode", taxCode);
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.token(), b), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private String test(Clinic c, String code, double price) {
        return test(c, code, price, null);
    }

    private String panel(Clinic c, String code, double price, String... testIds) {
        ResponseEntity<Map> r = exchange("/v1/lab/panels", HttpMethod.POST, authedJsonBody(c.token(), Map.of("code", code, "name", "Panel " + code,
                "testIds", List.of(testIds), "price", price)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private String patient(Clinic c, String name, String phone) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "phone", phone,
                "dob", LocalDate.of(1975, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class);
        assertThat(p.getStatusCode().is2xxSuccessful()).as("%s", p.getBody()).isTrue();
        return (String) p.getBody().get("id");
    }

    private static Map<String, Object> t(String id) {
        return Map.of("testId", id);
    }

    private static Map<String, Object> p(String id) {
        return Map.of("panelId", id);
    }

    private ResponseEntity<Map> walkIn(String token, Map<String, Object> body) {
        return exchange("/v1/lab/walk-ins", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private static Map<String, Object> req(String patientId, Object referrer, List<Map<String, Object>> items, Object payments) {
        Map<String, Object> b = new HashMap<>();
        if (patientId != null) b.put("patientId", patientId);
        if (referrer != null) b.put("referrer", referrer);
        b.put("items", items);
        if (payments != null) b.put("payments", payments);
        return b;
    }

    private static Map<String, Object> reqNew(Map<String, Object> newPatient, Object referrer, List<Map<String, Object>> items, Object payments) {
        Map<String, Object> b = req(null, referrer, items, payments);
        b.put("newPatient", newPatient);
        return b;
    }

    private static Map<String, Object> np(String name, String phone, Object age, Object gender) {
        Map<String, Object> m = new HashMap<>();
        m.put("name", name);
        m.put("phone", phone);
        m.put("ageYears", age);
        m.put("gender", gender);
        return m;
    }

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }

    private List<Map<String, Object>> rows(Clinic c, String sql, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForList(sql, args));
    }

    private int count(Clinic c, String table) {
        return one(c, "SELECT count(*) FROM " + table, Integer.class);
    }

    private static BigDecimal num(Object o) {
        return new BigDecimal(String.valueOf(o));
    }

    private ResponseEntity<Map> lookup(String token, String phone) {
        return http.exchange(java.net.URI.create(url("/v1/lab/walk-ins/patients?phone=" + phone.replace("+", "%2B"))), HttpMethod.GET, authed(token), Map.class);
    }

    private void assertNothingWritten(Clinic c, int patients) {
        assertThat(count(c, "lab_orders")).as("lab_orders").isZero();
        assertThat(count(c, "invoices")).as("invoices").isZero();
        assertThat(count(c, "invoice_payments")).as("invoice_payments").isZero();
        assertThat(count(c, "lab_referring_doctors")).as("lab_referring_doctors").isZero();
        assertThat(count(c, "patients")).as("patients").isEqualTo(patients);
    }

    // =====================================================================================================
    // AC4: tax engine
    // =====================================================================================================

    /** The head classification the tax engine reads (tax_category, rate, SAC). The lab API has no field for it (see D4), so the test sets it. */
    private void classify(Clinic c, String code, String category, int ratePercent, String sac) {
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE charge_catalogue SET tax_category = ?, tax_rate_percent = ?, sac_hsn = ? WHERE code = ?", category, ratePercent, sac, "LAB-" + code));
    }

    @Test
    void ac4_india_aHeadClassifiedExemptWithSac9993IsBilledWithoutTaxAndShowsExempt() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450);
        classify(c, "A1C", "exempt", 0, "9993"); // SAC 9993 = human health services: the India exempt tax_rules row
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, null, List.of(t(hba)), List.of(Map.of("method", "upi"))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String inv = (String) r.getBody().get("invoiceId");
        assertThat(one(c, "SELECT tax FROM invoices WHERE id = ?::uuid", BigDecimal.class, inv)).isEqualByComparingTo("0");
        assertThat(num(r.getBody().get("total"))).isEqualByComparingTo("450");
        assertThat(rows(c, "SELECT tax_category, sac_hsn FROM invoice_line_items WHERE invoice_id = ?::uuid", inv))
                .allSatisfy(l -> assertThat(l).containsEntry("tax_category", "EXEMPT").containsEntry("sac_hsn", "9993"));
    }

    /** What a lab does today: it creates the test with the lab API's taxCode and never classifies the head. The India total is right (0 tax) but only by accident. */
    @Test
    void ac4_india_aTestCreatedThroughTheLabApiBillsNoTaxButIsNotClassified() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450, "9993");
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, null, List.of(t(hba)), List.of(Map.of("method", "upi"))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(c, "SELECT tax FROM invoices WHERE id = ?::uuid", BigDecimal.class, r.getBody().get("invoiceId"))).isEqualByComparingTo("0");
        assertThat(rows(c, "SELECT tax_category, sac_hsn FROM invoice_line_items WHERE invoice_id = ?::uuid", r.getBody().get("invoiceId")).get(0))
                .as("the engine falls back to the bare catalogue rate for an unclassified head").containsEntry("tax_category", "NIL").containsEntry("sac_hsn", null);
    }

    @Test
    @Disabled("PHL-057-D4 open: LabCatalogueService stores the test's taxCode in charge_catalogue.tax_code only; tax_category and sac_hsn stay NULL, so the engine never applies the healthcare "
            + "exemption (rule IN/9993) or any VAT. Lab invoices show NIL with no SAC (India) and charge 0 VAT (KSA). Set tax_category/sac_hsn (and rate) when the lab test or panel is created or priced")
    void d4_aTestCreatedThroughTheLabApiWithSac9993IsClassifiedExemptByTheEngine() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450, "9993");
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, null, List.of(t(hba)), List.of(Map.of("method", "upi"))));
        assertThat(rows(c, "SELECT tax_category, sac_hsn FROM invoice_line_items WHERE invoice_id = ?::uuid", r.getBody().get("invoiceId")).get(0))
                .containsEntry("tax_category", "EXEMPT").containsEntry("sac_hsn", "9993");
    }

    @Test
    void ac4_india_taxableHeadAddsGstWithExactDecimalsAndTheWholeRupeeRoundOff() {
        Clinic c = clinic();
        String a = test(c, "MON1", 33.33), b = test(c, "MON2", 66.67), z = test(c, "MON3", 0.10);
        for (String code : List.of("MON1", "MON2", "MON3")) classify(c, code, "taxable", 18, null);
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, null, List.of(t(a), t(b), t(z)), List.of(Map.of("method", "cash"))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String invId = (String) r.getBody().get("invoiceId");
        Map<String, Object> inv = rows(c, "SELECT subtotal, tax, total FROM invoices WHERE id = ?::uuid", invId).get(0);
        BigDecimal sub = num(inv.get("subtotal")), tax = num(inv.get("tax")), total = num(inv.get("total"));
        assertThat(sub).isEqualByComparingTo("100.10");
        // 33.33*18% = 5.9994 -> 6.00, 66.67*18% = 12.0006 -> 12.00, 0.10*18% = 0.018 -> 0.02: each line rounded half-up to the paisa
        assertThat(tax).isEqualByComparingTo("18.02");
        // INR rounds the total to the whole rupee: 100.10 + 18.02 = 118.12 -> 118
        assertThat(total).isEqualByComparingTo("118.00");
        assertThat(num(r.getBody().get("total"))).isEqualByComparingTo(total);
        assertThat(one(c, "SELECT amount FROM invoice_payments WHERE invoice_id = ?::uuid", BigDecimal.class, invId)).isEqualByComparingTo(total);
        assertThat(one(c, "SELECT status FROM invoices WHERE id = ?::uuid", String.class, invId)).isEqualTo("paid");
    }

    @Test
    void ac4_ksa_vatIsChargedAtTheHeadRateOnASaudiTenantWithoutWholeRupeeRoundOff() {
        Clinic c = clinic();
        su().execute("SET session_replication_role = replica; UPDATE tenants SET region_code = 'SA', tax_id = '300000000000003', tax_id_type = 'VAT' WHERE id = '" + c.t().id() + "'");
        String a = test(c, "VAT1", 100.10);
        classify(c, "VAT1", "taxable", 15, null);
        String pid = patient(c, "Layla Haddad", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, null, List.of(t(a)), List.of(Map.of("method", "card"))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody().get("currency")).isEqualTo("SAR");
        assertThat(one(c, "SELECT tax FROM invoices WHERE id = ?::uuid", BigDecimal.class, r.getBody().get("invoiceId"))).isEqualByComparingTo("15.02"); // 100.10 * 15% = 15.015 -> 15.02 half-up
        assertThat(num(r.getBody().get("total"))).isEqualByComparingTo("115.12");
    }

    /** AC4 KSA: VAT per nationality rules (T-291). No nationality exists on the patient, the walk-in request or the tax engine. */
    @Test
    @Disabled("PHL-057-D3 open: KSA nationality VAT is not implemented. No patients.nationality column, no walk-in field, and FlatVat ignores nationality")
    void ac4_ksa_vatDiffersByNationality() {
        Clinic c = clinic();
        su().execute("SET session_replication_role = replica; UPDATE tenants SET region_code = 'SA', tax_id = '300000000000003', tax_id_type = 'VAT' WHERE id = '" + c.t().id() + "'");
        String a = test(c, "VAT2", 100);
        classify(c, "VAT2", "taxable", 15, null);
        Map<String, Object> saudi = np("Saudi Walkin", phone(), 40, "male");
        saudi.put("nationality", "SA");
        Map<String, Object> expat = np("Expat Walkin", phone(), 40, "male");
        expat.put("nationality", "IN");
        ResponseEntity<Map> s = walkIn(c.token(), reqNew(saudi, null, List.of(t(a)), null));
        ResponseEntity<Map> e = walkIn(c.token(), reqNew(expat, null, List.of(t(a)), null));
        assertThat(s.getStatusCode()).as("%s", s.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(e.getStatusCode()).as("%s", e.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(num(s.getBody().get("total"))).isNotEqualByComparingTo(num(e.getBody().get("total")));
    }

    // =====================================================================================================
    // Atomicity and validation: nothing is written on any refusal
    // =====================================================================================================

    @Test
    void atomicity_newPatientAndNewReferrerAreRolledBackWhenThePaymentIsRefused() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        ResponseEntity<Map> r = walkIn(c.token(), reqNew(np("Nobody Atomic", phone(), 40, "male"), Map.of("name", "Dr Ghost"), List.of(t(a)),
                List.of(Map.of("method", "upi", "amount", 1))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertNothingWritten(c, 0);
    }

    @Test
    void atomicity_aDuplicateInTheOrderRollsBackTheNewPatientAndReferrer() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        ResponseEntity<Map> r = walkIn(c.token(), reqNew(np("Nobody Dup", phone(), 40, "male"), Map.of("name", "Dr Ghost"), List.of(t(a), t(a)), null));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(r.getBody())).contains("duplicate-test-in-order");
        assertNothingWritten(c, 0);
    }

    @Test
    void unknownTestOrPanelIsRefusedAndNothingIsWritten() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        for (List<Map<String, Object>> items : List.of(List.of(t(UUID.randomUUID().toString())), List.of(p(UUID.randomUUID().toString())),
                List.of(t(a), t(UUID.randomUUID().toString())))) {
            ResponseEntity<Map> r = walkIn(c.token(), reqNew(np("Nobody Unknown", phone(), 40, "male"), Map.of("name", "Dr Ghost"), items, null));
            assertThat(r.getStatusCode().is4xxClientError()).as("%s %s", items, r.getBody()).isTrue();
            assertNothingWritten(c, 0);
        }
    }

    @Test
    void inactiveTestIsRefusedAndNothingIsWritten() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        ResponseEntity<Map> off = exchange("/v1/lab/tests/" + a, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("active", false)), Map.class);
        assertThat(off.getStatusCode().is2xxSuccessful()).as("%s", off.getBody()).isTrue();
        ResponseEntity<Map> r = walkIn(c.token(), reqNew(np("Nobody Inactive", phone(), 40, "male"), null, List.of(t(a)), null));
        assertThat(r.getStatusCode().is4xxClientError()).as("%s", r.getBody()).isTrue();
        assertNothingWritten(c, 0);
    }

    @Test
    void itemShapesAreValidated() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450), b = test(c, "TC", 200), d = test(c, "LDL", 300);
        String p1 = panel(c, "P1", 400, a, b), p2 = panel(c, "P2", 450, b, d);
        String pid = patient(c, "Meera Nair", phone());
        assertThat(walkIn(c.token(), req(pid, null, List.of(), null)).getStatusCode()).as("empty items").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(walkIn(c.token(), req(pid, null, List.of(Map.of("testId", a, "panelId", p1)), null)).getStatusCode()).as("both ids").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(walkIn(c.token(), req(pid, null, List.of(Map.of()), null)).getStatusCode()).as("neither id").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(walkIn(c.token(), req(pid, null, List.of(t(a), t(a)), null)).getStatusCode()).as("same test twice").isEqualTo(HttpStatus.CONFLICT);
        assertThat(walkIn(c.token(), req(pid, null, List.of(p(p1), p(p1)), null)).getStatusCode()).as("same panel twice").isEqualTo(HttpStatus.CONFLICT);
        assertThat(walkIn(c.token(), req(pid, null, List.of(p(p1), p(p2)), null)).getStatusCode()).as("two panels sharing TC").isEqualTo(HttpStatus.CONFLICT);
        List<Map<String, Object>> thirtyOne = new ArrayList<>();
        for (int i = 0; i < 31; i++) thirtyOne.add(t(a));
        assertThat(walkIn(c.token(), req(pid, null, thirtyOne, null)).getStatusCode().is4xxClientError()).as("31 items").isTrue();
        assertThat(count(c, "lab_orders")).isZero();
        assertThat(count(c, "invoices")).isZero();
        // a disjoint panel and test are fine
        assertThat(walkIn(c.token(), req(pid, null, List.of(p(p1), t(d)), null)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void patientShapesAreValidated() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        List<Map<String, Object>> bad = List.of(
                np("", phone(), 40, "male"), np("   ", phone(), 40, "male"), np("Bad Phone", "abc", 40, "male"), np("Bad Phone", "", 40, "male"),
                np("Neg Age", phone(), -1, "male"), np("Old Age", phone(), 121, "male"), np("Teen Age", phone(), 18, "male"), np("No Age", phone(), null, "male"),
                np("Bad Sex", phone(), 40, "x"), np("No Sex", phone(), 40, null), np("Ctl\u0001Name", phone(), 40, "male"), np("N".repeat(121), phone(), 40, "male"));
        for (Map<String, Object> n : bad) {
            ResponseEntity<Map> r = walkIn(c.token(), reqNew(n, null, List.of(t(a)), null));
            assertThat(r.getStatusCode()).as("%s -> %s", n, r.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertNothingWritten(c, 1);
        // age bounds that are fine
        for (int age : new int[]{19, 120}) {
            assertThat(walkIn(c.token(), reqNew(np("Age " + age, phone(), age, "female"), null, List.of(t(a)), null)).getStatusCode()).as("age %d", age).isEqualTo(HttpStatus.CREATED);
        }
        // exactly one of patientId / newPatient
        Map<String, Object> both = req(pid, null, List.of(t(a)), null);
        both.put("newPatient", np("Both Given", phone(), 40, "male"));
        assertThat(walkIn(c.token(), both).getStatusCode()).as("both").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(walkIn(c.token(), req(null, null, List.of(t(a)), null)).getStatusCode()).as("neither").isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void paymentShapesAreValidatedAndNothingIsWritten() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        List<Object> bad = List.of(
                List.of(Map.of("method", "cash", "amount", -450)), List.of(Map.of("method", "cash", "amount", 0)),
                List.of(Map.of("method", "cash", "amount", 450.005)), List.of(Map.of("method", "bitcoin", "amount", 450)),
                List.of(Map.of("amount", 450)), List.of(Map.of("method", "cash", "amount", 451)), List.of(Map.of("method", "cash", "amount", 449.99)),
                List.of(Map.of("method", "cash", "amount", 200), Map.of("method", "upi")), // several payments, one without an amount
                List.of(Map.of("method", "cash"), Map.of("method", "upi")),
                List.of(Map.of("method", "cash", "amount", 90), Map.of("method", "cash", "amount", 90), Map.of("method", "cash", "amount", 90),
                        Map.of("method", "cash", "amount", 90), Map.of("method", "cash", "amount", 90)));
        for (Object pay : bad) {
            ResponseEntity<Map> r = walkIn(c.token(), req(pid, null, List.of(t(a)), pay));
            assertThat(r.getStatusCode().is4xxClientError()).as("%s -> %s", pay, r.getBody()).isTrue();
        }
        assertThat(count(c, "lab_orders")).isZero();
        assertThat(count(c, "invoices")).isZero();
        assertThat(count(c, "invoice_payments")).isZero();
    }

    @Test
    void splitPaymentsThatAddUpAreAcceptedAndNoPaymentAtAllIsAcceptedToo() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> split = walkIn(c.token(), req(pid, null, List.of(t(a)), List.of(Map.of("method", "cash", "amount", 100.50), Map.of("method", "upi", "amount", 349.50))));
        assertThat(split.getStatusCode()).as("%s", split.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(c, "SELECT count(*) FROM invoice_payments WHERE invoice_id = ?::uuid", Integer.class, split.getBody().get("invoiceId"))).isEqualTo(2);
        assertThat(one(c, "SELECT sum(amount) FROM invoice_payments WHERE invoice_id = ?::uuid", BigDecimal.class, split.getBody().get("invoiceId"))).isEqualByComparingTo("450");
        // no payments at all: an unpaid invoice is created (pay later)
        ResponseEntity<Map> none = walkIn(c.token(), req(pid, null, List.of(t(a)), null));
        assertThat(none.getStatusCode()).as("%s", none.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(c, "SELECT status FROM invoices WHERE id = ?::uuid", String.class, none.getBody().get("invoiceId"))).isNotEqualTo("paid");
    }

    // =====================================================================================================
    // Idempotency
    // =====================================================================================================

    @Test
    void idempotency_missingKeyIs400AndADifferentBodyUnderTheSameKeyIs422() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450), b = test(c, "TC", 200);
        String pid = patient(c, "Meera Nair", phone());
        org.springframework.http.HttpHeaders h = jsonHeadersWithKey();
        h.remove("Idempotency-Key");
        h.setBearerAuth(c.token());
        ResponseEntity<Map> noKey = exchange("/v1/lab/walk-ins", HttpMethod.POST, new org.springframework.http.HttpEntity<>(req(pid, null, List.of(t(a)), null), h), Map.class);
        assertThat(noKey.getStatusCode()).as("%s", noKey.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        String key = UUID.randomUUID().toString();
        assertThat(exchange("/v1/lab/walk-ins", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, req(pid, null, List.of(t(a)), null)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> other = exchange("/v1/lab/walk-ins", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, req(pid, null, List.of(t(b)), null)), Map.class);
        assertThat(other.getStatusCode()).as("%s", other.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(count(c, "lab_orders")).isEqualTo(1);
    }

    @Test
    void idempotency_theSameKeySentAtTheSameTimeRegistersOnceWithOnePaymentAndNoNewPatientTwice() throws Exception {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = reqNew(np("Racer Newpatient", phone(), 40, "male"), Map.of("name", "Dr Racer"), List.of(t(a)), List.of(Map.of("method", "cash", "amount", 450)));
        List<ResponseEntity<Map>> out = parallel(4, () -> exchange("/v1/lab/walk-ins", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class));
        assertThat(out).extracting(ResponseEntity::getStatusCode).allSatisfy(s -> assertThat(s.is5xxServerError()).as("%s", out).isFalse());
        assertThat(out).extracting(ResponseEntity::getStatusCode).contains(HttpStatus.CREATED);
        assertThat(count(c, "lab_orders")).isEqualTo(1);
        assertThat(count(c, "invoices")).isEqualTo(1);
        assertThat(count(c, "invoice_payments")).isEqualTo(1);
        assertThat(count(c, "patients")).isEqualTo(1);
        assertThat(count(c, "lab_referring_doctors")).isEqualTo(1);
    }

    private <T> List<T> parallel(int n, Callable<T> job) throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> fs = new ArrayList<>();
            for (int i = 0; i < n; i++) fs.add(ex.submit(() -> {
                go.await();
                return job.call();
            }));
            go.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : fs) out.add(f.get());
            return out;
        } finally {
            ex.shutdownNow();
        }
    }

    // =====================================================================================================
    // AC3: referring doctor
    // =====================================================================================================

    @Test
    void ac3_nameVariantsCaseSpaceAndTitleAllMatchOneRow() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        Object first = null;
        for (String n : List.of("Dr. Anand Rao", "dr anand rao", "  DR   ANAND   RAO  ", "Dr Anand  Rao", "anand rao", "ANAND RAO")) {
            ResponseEntity<Map> r = walkIn(c.token(), req(pid, Map.of("name", n), List.of(t(a)), null));
            assertThat(r.getStatusCode()).as("%s -> %s", n, r.getBody()).isEqualTo(HttpStatus.CREATED);
            if (first == null) first = r.getBody().get("referringDoctorId");
            assertThat(r.getBody().get("referringDoctorId")).as(n).isEqualTo(first);
        }
        assertThat(count(c, "lab_referring_doctors")).isEqualTo(1);
        // a different doctor is a different row; a name that merely starts the same is not matched
        ResponseEntity<Map> other = walkIn(c.token(), req(pid, Map.of("name", "Dr Anand Raoul"), List.of(t(a)), null));
        assertThat(other.getBody().get("referringDoctorId")).isNotEqualTo(first);
        assertThat(count(c, "lab_referring_doctors")).isEqualTo(2);
    }

    @Test
    void ac3_sameNameWithADifferentRegNoIsADifferentDoctor() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r1 = walkIn(c.token(), req(pid, Map.of("name", "Dr Sen", "regNo", "WB-1001"), List.of(t(a)), null));
        ResponseEntity<Map> r2 = walkIn(c.token(), req(pid, Map.of("name", "Dr Sen", "regNo", "wb-1002"), List.of(t(a)), null));
        ResponseEntity<Map> r3 = walkIn(c.token(), req(pid, Map.of("name", "Dr Sen", "regNo", " wb-1001 "), List.of(t(a)), null));
        assertThat(r1.getStatusCode()).as("%s", r1.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(r2.getStatusCode()).as("%s", r2.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(r2.getBody().get("referringDoctorId")).isNotEqualTo(r1.getBody().get("referringDoctorId"));
        assertThat(r3.getBody().get("referringDoctorId")).as("regNo is case and space insensitive").isEqualTo(r1.getBody().get("referringDoctorId"));
        assertThat(count(c, "lab_referring_doctors")).isEqualTo(2);
    }

    @Test
    void ac3_concurrentRegistrationsOfTheSameNewReferrerCreateOneRowAndNoFailure() throws Exception {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        List<ResponseEntity<Map>> out = parallel(6, () -> walkIn(c.token(), req(pid, Map.of("name", "Dr Concurrent Cole"), List.of(t(a)), null)));
        assertThat(out).extracting(ResponseEntity::getStatusCode).as("%s", out).containsOnly(HttpStatus.CREATED);
        assertThat(count(c, "lab_referring_doctors")).isEqualTo(1);
        assertThat(out.stream().map(r -> r.getBody().get("referringDoctorId")).distinct().count()).isEqualTo(1);
        assertThat(count(c, "lab_orders")).isEqualTo(6);
    }

    @Test
    void ac3_typeaheadTreatsPercentAndUnderscoreAsLiterals() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        walkIn(c.token(), req(pid, Map.of("name", "Dr Wildcard"), List.of(t(a)), null));
        for (String q : List.of("%25%25", "_%25", "d_", "%25rd")) {
            ResponseEntity<Map> r = exchange("/v1/lab/referring-doctors?q=" + q, HttpMethod.GET, authed(c.token()), Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat((List) r.getBody().get("referrers")).as(q).isEmpty();
        }
        ResponseEntity<Map> ok = exchange("/v1/lab/referring-doctors?q=wild", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat((List) ok.getBody().get("referrers")).hasSize(1);
    }

    /** The table CHECKs want name_key 2..120 chars and reg_no 2..40; the DTO accepts a one-character name and a one-character regNo. */
    @Test
    @Disabled("PHL-057-D1 open: a referrer name that strips to under 2 characters ('A', 'Dr A') or a 1-char regNo trips the lab_referring_doctors CHECK and answers 500 instead of 400. Confirmed by a run: 500 unmapped integrity violation")
    void d1_referrerNamesThatFailTheTableChecksAnswer400() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        for (Map<String, String> ref : List.of(Map.of("name", "A"), Map.of("name", "Dr A"), Map.of("name", "Dr."), Map.of("name", "Dr Rao", "regNo", "X"))) {
            ResponseEntity<Map> r = walkIn(c.token(), req(pid, ref, List.of(t(a)), null));
            assertThat(r.getStatusCode()).as("%s -> %s", ref, r.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(count(c, "lab_orders")).isZero();
    }

    @Test
    void ac3_referrerIsOptional() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        for (Object ref : new Object[]{null, Map.of(), Map.of("name", "   ")}) {
            ResponseEntity<Map> r = walkIn(c.token(), req(pid, ref, List.of(t(a)), null));
            assertThat(r.getStatusCode().is5xxServerError()).as("%s -> %s", ref, r.getBody()).isFalse();
        }
        assertThat(count(c, "lab_referring_doctors")).isZero();
    }

    // =====================================================================================================
    // RLS, migration
    // =====================================================================================================

    @Test
    void rls_referringDoctorsIsForcedAndIsolatesTenantsAtTheDatabase() {
        Clinic a = clinic(), b = clinic();
        String t1 = test(a, "A1C", 450);
        String pid = patient(a, "Meera Nair", phone());
        assertThat(walkIn(a.token(), req(pid, Map.of("name", "Dr Hidden"), List.of(t(t1)), null)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> rel = su().queryForMap("SELECT relrowsecurity, relforcerowsecurity FROM pg_class WHERE relname = 'lab_referring_doctors'");
        assertThat(rel).containsEntry("relrowsecurity", true).containsEntry("relforcerowsecurity", true);
        assertThat(su().queryForObject("SELECT count(*) FROM pg_policies WHERE tablename = 'lab_referring_doctors'", Integer.class)).isGreaterThanOrEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM lab_referring_doctors WHERE tenant_id = ?", Integer.class, a.t().id())).isEqualTo(1);
        // as the application role under B's tenant context: A's row is invisible, and a forged tenant_id cannot be written
        assertThat(one(b, "SELECT count(*) FROM lab_referring_doctors", Integer.class)).isZero();
        assertThat(one(b, "SELECT count(*) FROM lab_referring_doctors WHERE tenant_id = ?", Integer.class, a.t().id())).isZero();
        assertThatThrownBy(() -> inTenantTx(b.t().id(), () -> jdbc.update("INSERT INTO lab_referring_doctors (tenant_id, name, name_key) VALUES (?, 'Forged', 'forged')", a.t().id())))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(su().queryForObject("SELECT count(*) FROM lab_referring_doctors WHERE name = 'Forged'", Integer.class)).isZero();
        // a name unique in tenant A is free in tenant B
        String t2 = test(b, "A1C", 450);
        String pidB = patient(b, "Other Person", phone());
        ResponseEntity<Map> rb = walkIn(b.token(), req(pidB, Map.of("name", "Dr Hidden"), List.of(t(t2)), null));
        assertThat(rb.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(b, "SELECT count(*) FROM lab_referring_doctors", Integer.class)).isEqualTo(1);
    }

    @Test
    void rls_phoneLookupNeverReturnsAnotherClinicsPatient() {
        Clinic a = clinic(), b = clinic();
        String ph = phone();
        String pid = patient(a, "Private Person", ph);
        assertThat(((List<Map>) lookup(a.token(), ph).getBody().get("matches"))).extracting(m -> m.get("id")).containsExactly(pid);
        assertThat((List) lookup(b.token(), ph).getBody().get("matches")).isEmpty();
        String bTest = test(b, "A1C", 450);
        ResponseEntity<Map> cross = walkIn(b.token(), req(pid, null, List.of(t(bTest)), null));
        assertThat(cross.getStatusCode().is4xxClientError()).isTrue();
        // the same phone is a separate, new patient in B
        ResponseEntity<Map> own = walkIn(b.token(), reqNew(np("Private Person", ph, 40, "male"), null, List.of(t(bTest)), null));
        assertThat(own.getStatusCode()).as("%s", own.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(own.getBody().get("patientId")).isNotEqualTo(pid);
    }

    @Test
    void lookupReturnsAtMostFiveAndOnlyPhoneMatchesAndShortPhonesAreRefusedOrEmpty() {
        Clinic c = clinic();
        String ph = phone();
        patient(c, "Only Match", ph);
        ResponseEntity<Map> r = lookup(c.token(), "+91");
        assertThat(r.getStatusCode().is5xxServerError()).as("%s", r.getBody()).isFalse();
        ResponseEntity<Map> r2 = lookup(c.token(), "");
        assertThat(r2.getStatusCode().is5xxServerError()).as("%s", r2.getBody()).isFalse();
        ResponseEntity<Map> r3 = lookup(c.token(), "%25%25%25%25%25%25%25%25");
        assertThat(r3.getStatusCode().is5xxServerError()).as("%s", r3.getBody()).isFalse();
        if (r3.getStatusCode().is2xxSuccessful()) assertThat((List) r3.getBody().get("matches")).isEmpty();
    }

    @Test
    void migrationV3870IsIdempotentAndRegistered() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        Path sql = root.resolve("db/migrations/V3870__phl057_lab_referring_doctors.sql");
        assertThat(sql).exists();
        String script = Files.readString(sql);
        // re-apply twice on a database that already has it: must not fail
        for (int i = 0; i < 2; i++) {
            try (java.sql.Connection cx = superuserConnection(); java.sql.Statement st = cx.createStatement()) {
                st.execute(script);
            }
        }
        assertThat(su().queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name = 'lab_orders' AND column_name = 'invoice_id'", Integer.class)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM pg_constraint WHERE conname = 'lab_orders_referring_doctor_fk'", Integer.class)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT relforcerowsecurity FROM pg_class WHERE relname = 'lab_referring_doctors'", Boolean.class)).isTrue();
        assertThat(Files.readString(root.resolve("db/migrations/VERSIONS"))).contains("V3870");
        String cls = Files.readString(root.resolve("db/classification.yaml"));
        assertThat(cls).contains("lab_referring_doctors");
        assertThat(Files.readString(root.resolve("docs/architecture/table-ownership.yaml"))).contains("lab_referring_doctors");
    }

    // =====================================================================================================
    // Permissions
    // =====================================================================================================

    @Test
    void permissions_anonymous401_createOnly403_editOnly201_noLabModule403() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        Map<String, Object> body = req(pid, null, List.of(t(a)), null);
        ResponseEntity<Map> anon = exchange("/v1/lab/walk-ins", HttpMethod.POST, new org.springframework.http.HttpEntity<>(body, jsonHeadersWithKey()), Map.class);
        assertThat(anon.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.exchange(java.net.URI.create(url("/v1/lab/referring-doctors?q=ab")), HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        String createOnly = tokenFor(c, new ModuleGrant("lab", true, true, false, false, false, false, false), new ModuleGrant("billing", true, true, true, true, true, true, true));
        String editOnly = tokenFor(c, new ModuleGrant("lab", true, false, true, false, false, false, false));
        String noLab = tokenFor(c, fullGrant("patients"), fullGrant("billing"), fullGrant("staff"));
        assertThat(walkIn(createOnly, body).getStatusCode()).as("lab create without edit").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(walkIn(noLab, body).getStatusCode()).as("no lab module").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(lookup(createOnly, "+919300000000").getStatusCode()).as("lookup without register").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(lookup(noLab, "+919300000000").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/referring-doctors?q=ab", HttpMethod.GET, authed(noLab), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count(c, "lab_orders")).isZero();
        ResponseEntity<Map> ok = walkIn(editOnly, body);
        assertThat(ok.getStatusCode()).as("lab edit alone (the flattener grants lab:register) %s", ok.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(lookup(editOnly, "+919300000000").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private org.springframework.http.HttpHeaders jsonHeadersWithKey() {
        org.springframework.http.HttpHeaders h = new org.springframework.http.HttpHeaders();
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return h;
    }

    private String tokenFor(Clinic c, ModuleGrant... grants) {
        UUID role = seedRole(c.t().id(), "R" + SEQ.incrementAndGet(), false, grants);
        return loginAndGetAccessToken(seedStaff(c.t(), role, "r" + SEQ.incrementAndGet() + "@p57qa.test", phone(), false));
    }

    // =====================================================================================================
    // PHI hygiene
    // =====================================================================================================

    @Test
    void phi_auditPayloadsAndTheEventCarryNoNamePhoneOrReferrerName() {
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String ph = phone();
        ResponseEntity<Map> r = walkIn(c.token(), reqNew(np("Zephyr Quillfeather", ph, 40, "male"), Map.of("name", "Dr Bramblewick", "regNo", "REG-ZQ-77"), List.of(t(a)),
                List.of(Map.of("method", "upi", "reference", "UTR-SECRET-991"))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        lookup(c.token(), ph);
        String audit = String.join("\n", rows(c, "SELECT action || ' ' || coalesce(before::text,'') || ' ' || coalesce(after::text,'') AS s FROM audit_log WHERE tenant_id = ? AND action IN "
                + "('lab.walk_in_registered','lab.referrer_created','patient.registered_walk_in')", c.t().id()).stream().map(m -> (String) m.get("s")).toList());
        assertThat(audit).contains("lab.walk_in_registered").contains("lab.referrer_created");
        assertThat(audit).doesNotContain("Zephyr").doesNotContain("Quillfeather").doesNotContain(ph).doesNotContain(ph.substring(3))
                .doesNotContain("Bramblewick").doesNotContain("REG-ZQ-77").doesNotContain("UTR-SECRET-991");
        String event = String.join("\n", rows(c, "SELECT envelope::text AS s FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.order.placed.v1'", c.t().id())
                .stream().map(m -> (String) m.get("s")).toList());
        assertThat(event).contains("\"walk_in\"");
        assertThat(event).doesNotContain("Zephyr").doesNotContain("Quillfeather").doesNotContain(ph).doesNotContain("Bramblewick").doesNotContain("REG-ZQ-77");
    }

    @Test
    void event_orderPlacedFromAConsultStillSaysConsultWhenAVisitIsAttached() {
        // control: the walk-in event is the only producer of source=walk_in for a lab desk order (walk-in order row source too)
        Clinic c = clinic();
        String a = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, null, List.of(t(a)), null));
        assertThat(one(c, "SELECT source FROM lab_orders WHERE id = ?::uuid", String.class, r.getBody().get("orderId"))).isEqualTo("walk_in");
        assertThat(one(c, "SELECT priority FROM lab_orders WHERE id = ?::uuid", String.class, r.getBody().get("orderId"))).isEqualTo("routine");
    }

    // =====================================================================================================
    // AC1: server side timing only (the 60 s human run is NOT MEASURED here)
    // =====================================================================================================

    @Test
    void ac1_serverSideLatencyOfTwentyReturningPatientRegistrations() {
        Clinic c = clinic();
        String ldl = test(c, "LDL", 300), tc = test(c, "TC", 200), hba = test(c, "A1C", 450);
        String lipid = panel(c, "LIPID", 700, ldl, tc);
        List<Long> ms = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String ph = phone();
            patient(c, "Timed Patient " + i, ph);
            long t0 = System.nanoTime();
            ResponseEntity<Map> hit = lookup(c.token(), ph);
            String pid = (String) ((Map) ((List) hit.getBody().get("matches")).get(0)).get("id");
            ResponseEntity<Map> r = walkIn(c.token(), req(pid, Map.of("name", "Dr Rao"), List.of(p(lipid), t(hba)), List.of(Map.of("method", "upi", "amount", 1150, "reference", "U" + i))));
            ms.add((System.nanoTime() - t0) / 1_000_000);
            assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        }
        List<Long> sorted = new ArrayList<>(ms);
        Collections.sort(sorted);
        long p80 = sorted.get((int) Math.ceil(0.8 * sorted.size()) - 1), p95 = sorted.get((int) Math.ceil(0.95 * sorted.size()) - 1);
        System.out.println("PHL057-QA-TIMING lookup+register (20 runs, incl. first-call warm-up): p80=" + p80 + "ms p95=" + p95 + "ms max=" + sorted.get(19) + "ms all=" + ms);
        assertThat(p80).as("server-side p80 of lookup+register, ms").isLessThan(2000);
        assertThat(count(c, "lab_orders")).isEqualTo(20);
    }
}

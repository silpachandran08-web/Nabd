package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-057: the lab front desk's walk-in: patient, referring doctor, lab order and a paid invoice in one call. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl057LabWalkInApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 100_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
    }

    private String phone() {
        return "+9194" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] grants = java.util.Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, grants), "o" + SEQ.incrementAndGet() + "@p57.test", phone(), false);
        return new Clinic(t, o, loginAndGetAccessToken(o));
    }

    private String test(Clinic c, String code, double price) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.token(), Map.of("code", code, "name", "Test " + code, "sampleType", "serum",
                "container", "sst_gold", "volumeMl", 3, "unit", "mg/dL", "tatMinutes", 240, "price", price)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private String panel(Clinic c, String code, double price, String... testIds) {
        ResponseEntity<Map> r = exchange("/v1/lab/panels", HttpMethod.POST, authedJsonBody(c.token(), Map.of("code", code, "name", "Panel " + code,
                "testIds", List.of(testIds), "price", price)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private String patient(Clinic c, String name, String phone) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "phone", phone,
                "dob", LocalDate.of(1980, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class);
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

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }

    private List<Map<String, Object>> rows(Clinic c, String sql, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForList(sql, args));
    }

    /** The phone goes in the query encoded once (the String-URL overload would encode the % again). */
    private ResponseEntity<Map> lookup(String token, String phone) {
        return http.exchange(java.net.URI.create(url("/v1/lab/walk-ins/patients?phone=" + phone.replace("+", "%2B"))), HttpMethod.GET, authed(token), Map.class);
    }

    private static BigDecimal num(Object o) {
        return new BigDecimal(String.valueOf(o));
    }

    // ---- AC1, AC3, AC5-part: returning patient, panel + test, UPI, referrer typed by name ----
    @Test
    void ac1_returningPatientPanelAndTestPaidByUpi() {
        Clinic c = clinic();
        String ldl = test(c, "LDL", 300), tc = test(c, "TC", 200), hba = test(c, "A1C", 450);
        String lipid = panel(c, "LIPID", 700, ldl, tc);
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, Map.of("name", "Dr. Rao"), List.of(p(lipid), t(hba)),
                List.of(Map.of("method", "upi", "amount", 1150, "reference", "UPI123"))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) r.getBody().get("orderId");
        String invoiceId = (String) r.getBody().get("invoiceId");
        assertThat(num(r.getBody().get("total"))).isEqualByComparingTo("1150");
        assertThat((Integer) r.getBody().get("accessionsPending")).isEqualTo(1);
        Map<String, Object> o = rows(c, "SELECT source, referring_doctor_id::text AS rd, invoice_id::text AS inv, patient_id::text AS pid FROM lab_orders WHERE id = ?::uuid", orderId).get(0);
        assertThat(o.get("source")).isEqualTo("walk_in");
        assertThat(o.get("inv")).isEqualTo(invoiceId);
        assertThat(o.get("pid")).isEqualTo(pid);
        assertThat(o.get("rd")).isEqualTo(r.getBody().get("referringDoctorId"));
        assertThat(rows(c, "SELECT status, paid FROM invoices WHERE id = ?::uuid", invoiceId).get(0)).containsEntry("status", "paid");
        assertThat(one(c, "SELECT method FROM invoice_payments WHERE invoice_id = ?::uuid", String.class, invoiceId)).isEqualTo("upi");
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE action = 'lab.walk_in_registered' AND entity_id = ?::uuid", Integer.class, orderId)).isEqualTo(1);
        assertThat(rows(c, "SELECT envelope->'data'->>'source' AS source FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.order.placed.v1' "
                + "AND envelope->'data'->>'orderId' = ?", c.t().id(), orderId)).extracting(x -> x.get("source")).containsExactly("walk_in");
    }

    @Test
    void phoneLookupFindsTheReturningPatientAndIsEmptyOtherwise() {
        Clinic c = clinic();
        String ph = phone();
        String pid = patient(c, "Asha Verma", ph);
        ResponseEntity<Map> hit = lookup(c.token(), ph);
        assertThat(hit.getStatusCode()).as("%s", hit.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(((List<Map>) hit.getBody().get("matches"))).extracting(m -> m.get("id")).containsExactly(pid);
        ResponseEntity<Map> none = lookup(c.token(), phone());
        assertThat((List) none.getBody().get("matches")).isEmpty();
    }

    // ---- AC2: a new patient needs only name, phone, age and sex ----
    @Test
    void ac2_newPatientWithMinimalFields() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450);
        String ph = phone();
        Map<String, Object> b = req(null, null, List.of(t(hba)), List.of(Map.of("method", "cash", "amount", 450)));
        b.put("newPatient", Map.of("name", "Ravi Kumar", "phone", ph, "ageYears", 42, "gender", "male"));
        ResponseEntity<Map> r = walkIn(c.token(), b);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> pt = rows(c, "SELECT dob_year_only, dob FROM patients WHERE id = ?::uuid", r.getBody().get("patientId")).get(0);
        assertThat(pt.get("dob_year_only")).isEqualTo(true);
        assertThat(String.valueOf(pt.get("dob"))).isEqualTo(LocalDate.of(LocalDate.now().getYear() - 42, 1, 1).toString());
        assertThat(r.getBody().get("referringDoctorId")).isNull();
    }

    @Test
    void newPatientUnder19IsRefusedAndNothingIsWritten() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450);
        Map<String, Object> b = req(null, null, List.of(t(hba)), null);
        b.put("newPatient", Map.of("name", "Tiny Tot", "phone", phone(), "ageYears", 7, "gender", "male"));
        ResponseEntity<Map> r = walkIn(c.token(), b);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(one(c, "SELECT count(*) FROM lab_orders", Integer.class)).isZero();
    }

    @Test
    void samePhoneAndNameIsADuplicateUnlessConfirmed() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450);
        String ph = phone();
        patient(c, "Ravi Kumar", ph);
        Map<String, Object> np = new HashMap<>(Map.of("name", "Ravi Kumar", "phone", ph, "ageYears", 42, "gender", "male"));
        Map<String, Object> b = req(null, null, List.of(t(hba)), null);
        b.put("newPatient", np);
        ResponseEntity<Map> r = walkIn(c.token(), b);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(one(c, "SELECT count(*) FROM lab_orders", Integer.class)).isZero();
        assertThat(one(c, "SELECT count(*) FROM patients", Integer.class)).isEqualTo(1);
        np.put("confirmedNotDuplicate", true);
        assertThat(walkIn(c.token(), b).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    // ---- AC3: the referring doctor is matched or created ----
    @Test
    void ac3_referrerIsMatchedOrCreated() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> a = walkIn(c.token(), req(pid, Map.of("name", "Dr. Rao"), List.of(t(hba)), null));
        ResponseEntity<Map> b = walkIn(c.token(), req(pid, Map.of("name", "dr  RAO"), List.of(t(hba)), null));
        assertThat(a.getStatusCode()).as("%s", a.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("referringDoctorId")).isNotNull().isEqualTo(a.getBody().get("referringDoctorId"));
        assertThat(one(c, "SELECT count(*) FROM lab_referring_doctors", Integer.class)).isEqualTo(1);
        // a registration number later fills the nameless row rather than adding another
        ResponseEntity<Map> withReg = walkIn(c.token(), req(pid, Map.of("name", "Dr Rao", "regNo", "KMC-4411"), List.of(t(hba)), null));
        assertThat(withReg.getBody().get("referringDoctorId")).isEqualTo(a.getBody().get("referringDoctorId"));
        assertThat(one(c, "SELECT reg_no FROM lab_referring_doctors", String.class)).isEqualTo("KMC-4411");
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE action = 'lab.referrer_created'", Integer.class)).isEqualTo(1);
        // typeahead
        ResponseEntity<Map> hits = exchange("/v1/lab/referring-doctors?q=ra", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(((List<Map>) hits.getBody().get("referrers"))).extracting(x -> x.get("id")).containsExactly(a.getBody().get("referringDoctorId"));
        ResponseEntity<Map> blank = exchange("/v1/lab/referring-doctors?q=", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat((List) blank.getBody().get("referrers")).isEmpty();
    }

    // ---- AC5: a panel plus an overlapping test is refused before billing ----
    @Test
    void ac5_panelPlusOverlappingTestIs409AndNothingIsWritten() {
        Clinic c = clinic();
        String ldl = test(c, "LDL", 300), tc = test(c, "TC", 200);
        String lipid = panel(c, "LIPID", 450, ldl, tc);
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, Map.of("name", "Dr Rao"), List.of(p(lipid), t(ldl)), null));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(r.getBody())).contains("duplicate-test-in-order");
        assertThat(one(c, "SELECT count(*) FROM lab_orders", Integer.class)).isZero();
        assertThat(one(c, "SELECT count(*) FROM invoices", Integer.class)).isZero();
        assertThat(one(c, "SELECT count(*) FROM lab_referring_doctors", Integer.class)).isZero();
    }

    @Test
    void paymentsThatDoNotAddUpAre422AndNothingIsWritten() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, null, List.of(t(hba)), List.of(Map.of("method", "upi", "amount", 400))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(one(c, "SELECT count(*) FROM lab_orders", Integer.class)).isZero();
        assertThat(one(c, "SELECT count(*) FROM invoices", Integer.class)).isZero();
    }

    // ---- AC4 (India part): a head marked exempt bills no tax ----
    @Test
    void aPaymentWithoutAnAmountTakesTheWholeBill() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, null, List.of(t(hba)), List.of(Map.of("method", "upi"))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(c, "SELECT amount FROM invoice_payments WHERE invoice_id = ?::uuid", BigDecimal.class, r.getBody().get("invoiceId"))).isEqualByComparingTo(num(r.getBody().get("total")));
        assertThat(one(c, "SELECT status FROM invoices WHERE id = ?::uuid", String.class, r.getBody().get("invoiceId"))).isEqualTo("paid");
    }

    @Test
    void ac4_exemptHeadIsBilledWithoutTax() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE charge_catalogue SET tax_category = 'exempt', tax_rate_percent = 0 WHERE code = 'LAB-A1C'"));
        String pid = patient(c, "Meera Nair", phone());
        ResponseEntity<Map> r = walkIn(c.token(), req(pid, null, List.of(t(hba)), null));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(num(r.getBody().get("total"))).isEqualByComparingTo("450");
        assertThat(one(c, "SELECT tax FROM invoices WHERE id = ?::uuid", BigDecimal.class, r.getBody().get("invoiceId"))).isEqualByComparingTo("0");
    }

    @Test
    void theSameIdempotencyKeyRegistersOnce() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        String key = UUID.randomUUID().toString();
        Map<String, Object> b = req(pid, Map.of("name", "Dr Rao"), List.of(t(hba)), List.of(Map.of("method", "cash", "amount", 450)));
        ResponseEntity<Map> a = exchange("/v1/lab/walk-ins", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, b), Map.class);
        ResponseEntity<Map> again = exchange("/v1/lab/walk-ins", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, b), Map.class);
        assertThat(a.getStatusCode()).as("%s", a.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(again.getBody().get("orderId")).isEqualTo(a.getBody().get("orderId"));
        assertThat(one(c, "SELECT count(*) FROM lab_orders", Integer.class)).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM invoices", Integer.class)).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM invoice_payments", Integer.class)).isEqualTo(1);
    }

    // ---- RLS and permission ----
    @Test
    void otherClinicSeesNoneOfThisClinicsReferrersOrPatients() {
        Clinic a = clinic(), b = clinic();
        String hba = test(a, "A1C", 450);
        String ph = phone();
        String pid = patient(a, "Meera Nair", ph);
        ResponseEntity<Map> r = walkIn(a.token(), req(pid, Map.of("name", "Dr Rao"), List.of(t(hba)), null));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(a, "SELECT count(*) FROM lab_referring_doctors", Integer.class)).isEqualTo(1);
        assertThat(one(b, "SELECT count(*) FROM lab_referring_doctors", Integer.class)).isZero();
        ResponseEntity<Map> hits = exchange("/v1/lab/referring-doctors?q=rao", HttpMethod.GET, authed(b.token()), Map.class);
        assertThat((List) hits.getBody().get("referrers")).isEmpty();
        ResponseEntity<Map> pm = lookup(b.token(), ph);
        assertThat((List) pm.getBody().get("matches")).isEmpty();
        String bTest = test(b, "A1C", 450);
        ResponseEntity<Map> cross = walkIn(b.token(), req(pid, null, List.of(t(bTest)), null));
        assertThat(cross.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> crossRef = walkIn(b.token(), req(null, Map.of("id", r.getBody().get("referringDoctorId").toString()), List.of(t(bTest)), null));
        assertThat(crossRef.getStatusCode().is4xxClientError()).isTrue();
        assertThat(one(b, "SELECT count(*) FROM lab_orders", Integer.class)).isZero();
    }

    @Test
    void staffWithoutLabEditCannotRegisterAWalkIn() {
        Clinic c = clinic();
        String hba = test(c, "A1C", 450);
        String pid = patient(c, "Meera Nair", phone());
        UUID role = seedRole(c.t().id(), "Viewer " + SEQ.incrementAndGet(), false, new ModuleGrant("lab", true, false, false, false, false, false, false));
        String token = loginAndGetAccessToken(seedStaff(c.t(), role, "v" + SEQ.incrementAndGet() + "@p57.test", phone(), false));
        assertThat(walkIn(token, req(pid, null, List.of(t(hba)), null)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/referring-doctors?q=rao", HttpMethod.GET, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}

package com.nabd.hms.clinical;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-015 fixtures: a clinic whose licensed doctor orders potassium, a technician enters it and a pathologist validates it (the PHL-050 flow). */
@SuppressWarnings({"unchecked", "rawtypes"})
abstract class Cln015Base extends ApiTestBase {

    static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 700_000);
    static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    @Autowired
    protected OutboxDispatcher dispatcher;

    /** doctor = the licensed ordering doctor (clinical view+edit, no approve); approver = clinical:approve, may see every doctor's results; other = a second licensed doctor. */
    record Clinic(SeededTenant t, String owner, String doctor, UUID doctorId, String other, UUID otherId, String approver, String tech, String pathologist, String testId) {
    }

    record Sample(String id, String orderId, String patientId, String entryId, String resultId) {
    }

    static String phone() {
        return "+9197" + (10000000 + SEQ.incrementAndGet());
    }

    private String staff(SeededTenant t, String role, boolean licensed, ModuleGrant clinical, ModuleGrant lab, UUID[] idOut) {
        ModuleGrant[] grants = Arrays.stream(MODULES).map(m -> "lab".equals(m) ? lab : "clinical".equals(m) ? clinical : fullGrant(m)).toArray(ModuleGrant[]::new);
        SeededStaff s = seedStaff(t, seedRole(t.id(), role + SEQ.incrementAndGet(), false, grants), role.toLowerCase() + SEQ.incrementAndGet() + "@c15.test", phone(), false);
        if (licensed) ClinicianFixture.licensed(s);
        if (idOut != null) idOut[0] = s.id();
        return loginAndGetAccessToken(s);
    }

    Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@c15.test", phone(), false);
        String owner = loginAndGetAccessToken(o);
        ModuleGrant clinical = new ModuleGrant("clinical", true, true, true, false, false, false, false);
        ModuleGrant orderer = new ModuleGrant("lab", true, true, false, false, false, false, false);
        UUID[] d = new UUID[1], d2 = new UUID[1];
        String doctor = staff(t, "Doctor", true, clinical, orderer, d);
        String other = staff(t, "Doctor", true, clinical, orderer, d2);
        String approver = staff(t, "Approver", true, fullGrant("clinical"), orderer, null);
        String tech = staff(t, "Technician", false, clinical, new ModuleGrant("lab", true, false, true, false, false, false, false), null);
        String path = staff(t, "Pathologist", false, clinical, new ModuleGrant("lab", true, false, false, false, true, false, false), null);
        template(t, "lab_critical_attention", 1, "An urgent lab result needs your attention: {{1}}");
        template(t, "secure_link", 2, "Hello {{1}}, a secure message from your clinic is ready. Open it here: {{2}}");
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(owner, Map.of("code", "K" + SEQ.incrementAndGet(), "name", "Potassium",
                "sampleType", "serum", "container", "sst_gold", "volumeMl", 3, "unit", "mmol/L", "tatMinutes", 240, "price", 100)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String testId = (String) r.getBody().get("id");
        Map<String, Object> band = new HashMap<>(Map.of("sex", "any", "ageMinDays", 0, "low", new BigDecimal("3.5"), "high", new BigDecimal("5.1"),
                "criticalHigh", new BigDecimal("6.0")));
        assertThat(exchange("/v1/lab/tests/" + testId + "/ranges", HttpMethod.PUT, authedJsonBody(owner, Map.of("ranges", List.of(band))), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        return new Clinic(t, owner, doctor, d[0], other, d2[0], approver, tech, path, testId);
    }

    void template(SeededTenant t, String name, int params, String body) {
        inTenantTx(t.id(), () -> jdbc.update("DELETE FROM whatsapp_templates WHERE tenant_id = ? AND name = ?", t.id(), name));
        inTenantTx(t.id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', ?, ?, 'approved')""", t.id(), name, "m_" + UUID.randomUUID().toString().substring(0, 8), body, params));
    }

    /** A patient with a phone and messaging consent, checked in to the doctor. */
    String[] patientVisit(Clinic c, UUID doctorId) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("name", "Result Person" + SEQ.incrementAndGet(),
                "phone", phone(), "dob", java.time.LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "male")), Map.class);
        assertThat(p.getStatusCode().is2xxSuccessful()).as("%s", p.getBody()).isTrue();
        String patientId = (String) p.getBody().get("id");
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?, ?::uuid, 'messaging', NULL)", c.t().id(), patientId));
        return new String[]{patientId, checkIn(c, patientId, doctorId)};
    }

    String checkIn(Clinic c, String patientId, UUID doctorId) {
        ResponseEntity<Map> q = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("patientId", patientId, "doctorId", doctorId.toString())), Map.class);
        assertThat(q.getStatusCode().is2xxSuccessful()).as("%s", q.getBody()).isTrue();
        return (String) q.getBody().get("id");
    }

    /** The doctor orders potassium for a new patient; the technician enters {@code value}; the pathologist validates (and so releases) it. */
    Sample validated(Clinic c, String value) {
        String[] pv = patientVisit(c, c.doctorId());
        return validatedFor(c, pv[0], pv[1], value);
    }

    Sample validatedFor(Clinic c, String patientId, String entry, String value) {
        ResponseEntity<Map> o = exchange("/v1/lab/orders", HttpMethod.POST, authedJsonBody(c.doctor(), Map.of("patientId", patientId, "queueEntryId", entry,
                "items", List.of(Map.of("testId", c.testId())), "priority", "routine", "destination", Map.of("kind", "inhouse"))), Map.class);
        assertThat(o.getStatusCode()).as("%s", o.getBody()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) o.getBody().get("orderId");
        List<Map<String, Object>> orders = (List<Map<String, Object>>) exchange("/v1/lab/orders?queueEntryId=" + entry, HttpMethod.GET, authed(c.owner()), Map.class)
                .getBody().get("items");
        String item = (String) ((List<Map<String, Object>>) orders.get(0).get("items")).get(0).get("id");
        ResponseEntity<Map> col = exchange("/v1/lab/orders/" + orderId + "/collections", HttpMethod.POST, authedJsonBody(c.owner(), Map.of(
                "identityCheck", Map.of("method", "name_dob"), "collectedAt", "2026-11-24T10:00:00Z",
                "containers", List.of(Map.of("container", "SST", "testItemIds", List.of(item))))), Map.class);
        assertThat(col.getStatusCode()).as("%s", col.getBody()).isEqualTo(HttpStatus.CREATED);
        String sampleId = (String) ((List<Map<String, Object>>) col.getBody().get("samples")).get(0).get("sampleId");
        ResponseEntity<Map> e = exchange("/v1/lab/samples/" + sampleId + "/results", HttpMethod.PUT, authedJsonBody(c.tech(),
                Map.of("results", List.of(Map.of("orderItemId", item, "value", new BigDecimal(value))))), Map.class);
        assertThat(e.getStatusCode()).as("%s", e.getBody()).isEqualTo(HttpStatus.OK);
        String rid = (String) ((List<Map<String, Object>>) e.getBody().get("results")).get(0).get("id");
        ResponseEntity<Map> v = exchange("/v1/lab/samples/" + sampleId + "/validation", HttpMethod.POST, authedJsonBody(c.pathologist(),
                Map.of("resultIds", List.of(rid), "pin", STAFF_PIN)), Map.class);
        assertThat(v.getStatusCode()).as("%s", v.getBody()).isEqualTo(HttpStatus.OK);
        return new Sample(sampleId, orderId, patientId, entry, rid);
    }

    void deliver() {
        for (int i = 0; i < 5; i++) dispatcher.poll();
    }

    ResponseEntity<Map> inbox(String token, String query) {
        return exchange("/v1/clinical/results-inbox" + query, HttpMethod.GET, authed(token), Map.class);
    }

    List<Map<String, Object>> items(String token, String query) {
        ResponseEntity<Map> r = inbox(token, query);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    ResponseEntity<Map> acknowledge(String token, String id, Map<String, Object> body) {
        return exchange("/v1/clinical/results-inbox/" + id + "/acknowledge", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }
}

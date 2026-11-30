package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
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
 * PHL-048: pathologist validation with the PIN step-up, the same-user rule and single-person mode, amendment as a new version that
 * keeps the old one, the append-only version table and tenant isolation. The QC block (AC4) is LabValidationQcTest.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl048LabValidationApiTest extends ApiTestBase {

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
        SeededStaff s = seedStaff(t, seedRole(t.id(), role, true, grants), role.toLowerCase() + SEQ.incrementAndGet() + "@p48.test", phone(), false);
        if (idOut != null) idOut[0] = s.id();
        return loginAndGetAccessToken(s);
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@p48.test", phone(), false);
        UUID[] pid = new UUID[1];
        String tech = staff(t, "Technician", new ModuleGrant("lab", true, false, true, false, false, false, false), null);
        String path = staff(t, "Pathologist", new ModuleGrant("lab", true, false, false, false, true, false, false), pid);
        String doc = staff(t, "Doctor", new ModuleGrant("lab", true, true, false, false, false, false, false), null);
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

    // ---- AC1: the queue shows the sample with flags; a wrong PIN changes nothing; the right PIN validates and releases every result ----
    @Test
    void thePathologistValidatesAWholeSampleAfterThePinStepUp() {
        Clinic c = clinic();
        LinkedHashMap<String, String> tests = new LinkedHashMap<>();
        tests.put("K", test(c, "K", "3.5", "5.1", "6.5"));
        tests.put("NA", test(c, "NA", "135", "145", null));
        Sample s = sample(c, tests);
        Map<String, String> ids = enter(c.tech(), s, new LinkedHashMap<>(Map.of("K", "6.6", "NA", "140")));

        ResponseEntity<Map> q = exchange("/v1/lab/validation", HttpMethod.GET, authed(c.pathologist()), Map.class);
        assertThat(q.getStatusCode()).as("%s", q.getBody()).isEqualTo(HttpStatus.OK);
        Map<String, Object> mine = ((List<Map<String, Object>>) q.getBody().get("samples")).stream().filter(x -> s.id().equals(x.get("sampleId"))).findFirst().orElseThrow();
        List<Map<String, Object>> rows = (List<Map<String, Object>>) mine.get("results");
        assertThat(rows).hasSize(2);
        Map<String, Object> k = rows.stream().filter(x -> ids.get("K").equals(x.get("id"))).findFirst().orElseThrow();
        assertThat(k).containsEntry("flag", "C").containsEntry("qcStatus", "none").containsEntry("ownEntry", false);
        assertThat(exchange("/v1/lab/validation", HttpMethod.GET, authed(c.tech()), Map.class).getStatusCode()).as("no lab:validate").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(validate(c.tech(), s, List.copyOf(ids.values()), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<Map> wrong = validate(c.pathologist(), s, List.copyOf(ids.values()), "9999");
        assertThat(wrong.getStatusCode()).as("%s", wrong.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(slug(wrong)).endsWith("pin-invalid");
        assertThat(one(c, "SELECT count(*) FROM lab_results WHERE tenant_id = ? AND sample_id = ?::uuid AND status = 'entered'", Integer.class, c.t().id(), s.id())).isEqualTo(2);

        ResponseEntity<Map> ok = validate(c.pathologist(), s, List.copyOf(ids.values()), STAFF_PIN);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("selfValidated", false);
        assertThat(one(c, "SELECT count(*) FROM lab_results WHERE tenant_id = ? AND sample_id = ?::uuid AND status = 'released' AND validated_by = ? "
                + "AND validated_at IS NOT NULL", Integer.class, c.t().id(), s.id(), c.pathologistId())).isEqualTo(2);
        assertThat(one(c, "SELECT count(*) FROM lab_result_versions WHERE tenant_id = ? AND version = 1 AND result_id = ANY (?::uuid[])", Integer.class,
                c.t().id(), ids.values().toArray(new String[0]))).isEqualTo(2);
        assertThat(one(c, "SELECT status FROM lab_orders WHERE tenant_id = ? AND id = ?::uuid", String.class, c.t().id(), s.orderId())).isEqualTo("released");
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE action = 'lab.results_validated' AND entity_id = ?::uuid AND after->>'selfValidated' = 'false'",
                Integer.class, s.id())).isEqualTo(1);
        String event = one(c, "SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.result.validated.v1' "
                + "AND envelope->'data'->>'sampleId' = ?", String.class, c.t().id(), s.id());
        assertThat(event).contains("\"critical\": true").doesNotContain("value"); // no result value (PHI); "6.6" alone also matched the timestamp
        assertThat(exchange("/v1/lab/results/" + ids.get("K"), HttpMethod.GET, authed(c.doctor()), Map.class).getStatusCode()).as("released to the doctor").isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> again = validate(c.pathologist(), s, List.copyOf(ids.values()), STAFF_PIN);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(again)).endsWith("not-awaiting-validation");
    }

    // ---- AC2: the person who entered a result cannot validate it, unless the lab runs single-person mode (then it is flagged) ----
    @Test
    void theSameUserIsRefusedUnlessSinglePersonModeWhichIsFlaggedInAudit() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("NA", test(c, "NA", "135", "145", null))));
        Map<String, String> ids = enter(c.owner(), s, Map.of("NA", "140"));

        ResponseEntity<Map> refused = validate(c.owner(), s, List.copyOf(ids.values()), STAFF_PIN);
        assertThat(refused.getStatusCode()).as("%s", refused.getBody()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(slug(refused)).endsWith("same-user-validation");

        ResponseEntity<Map> set = exchange("/v1/lab/setup", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("singlePersonValidation", true)), Map.class);
        assertThat(set.getStatusCode()).as("%s", set.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(set.getBody()).containsEntry("singlePersonValidation", true);
        ResponseEntity<Map> ok = validate(c.owner(), s, List.copyOf(ids.values()), STAFF_PIN);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("selfValidated", true);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE action = 'lab.results_validated' AND entity_id = ?::uuid AND after->>'selfValidated' = 'true'",
                Integer.class, s.id())).isEqualTo(1);
    }

    // ---- AC3: K 6.6 amended to 4.6 (haemolysed): v2 is current, v1 is kept, the report says amended and the doctor is notified ----
    @Test
    void anAmendmentIsANewVersionThatKeepsTheOldOne() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = enter(c.tech(), s, Map.of("K", "6.6")).get("K");
        ResponseEntity<Map> early = amend(c.pathologist(), k, "4.6", "haemolysed");
        assertThat(early.getStatusCode()).as("%s", early.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(early)).endsWith("not-released");
        assertThat(validate(c.pathologist(), s, List.of(k), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> a = amend(c.pathologist(), k, "4.6", "haemolysed sample");
        assertThat(a.getStatusCode()).as("%s", a.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(a.getBody()).containsEntry("version", 2).containsEntry("flag", "N");
        Map<String, Object> report = exchange("/v1/lab/results/" + k, HttpMethod.GET, authed(c.doctor()), Map.class).getBody();
        assertThat(report).containsEntry("status", "amended");
        assertThat(((Number) report.get("value")).doubleValue()).isEqualTo(4.6);
        List<Map<String, Object>> versions = inTenantTx(c.t().id(), () -> jdbc.queryForList(
                "SELECT version, value_numeric, reason FROM lab_result_versions WHERE tenant_id = ? AND result_id = ?::uuid ORDER BY version", c.t().id(), k));
        assertThat(versions).hasSize(2);
        assertThat(((BigDecimal) versions.get(0).get("value_numeric")).compareTo(new BigDecimal("6.6"))).isZero();
        assertThat(((BigDecimal) versions.get(1).get("value_numeric")).compareTo(new BigDecimal("4.6"))).isZero();
        assertThat(versions.get(1).get("reason")).isEqualTo("haemolysed sample");
        assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.result.amended.v1' "
                + "AND envelope->'data'->>'resultId' = ? AND envelope->'data'->>'resultVersion' = '2'", Integer.class, c.t().id(), k)).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE action = 'lab.result_amended' AND entity_id = ?::uuid", Integer.class, k)).isEqualTo(1);
        // the amend dialog's list: the released view shows it as amended, the pending queue no longer does
        String released = exchange("/v1/lab/validation?view=released", HttpMethod.GET, authed(c.pathologist()), String.class).getBody();
        assertThat(released).contains(k).contains("\"status\":\"amended\"");
        assertThat(exchange("/v1/lab/validation", HttpMethod.GET, authed(c.pathologist()), String.class).getBody()).doesNotContain(k);

        // the entry screen cannot add a second live result next to the amended one
        ResponseEntity<Map> reentry = exchange("/v1/lab/samples/" + s.id() + "/results", HttpMethod.PUT, authedJsonBody(c.tech(), Map.of("results",
                List.of(Map.of("orderItemId", s.items().get("K"), "value", new BigDecimal("5.0"))))), Map.class);
        assertThat(reentry.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(amend(c.pathologist(), k, "4.7", "transcription").getBody()).containsEntry("version", 3);
        assertThat(one(c, "SELECT count(*) FROM lab_result_versions WHERE tenant_id = ? AND result_id = ?::uuid", Integer.class, c.t().id(), k)).isEqualTo(3);
    }

    @Test
    void resultVersionsAreAppendOnly() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("NA", test(c, "NA", "135", "145", null))));
        String id = enter(c.tech(), s, Map.of("NA", "140")).get("NA");
        assertThat(validate(c.pathologist(), s, List.of(id), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThatThrownBy(() -> inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_result_versions SET reason = 'x' WHERE tenant_id = ?", c.t().id())))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> inTenantTx(c.t().id(), () -> jdbc.update("DELETE FROM lab_result_versions WHERE tenant_id = ?", c.t().id())))
                .hasMessageContaining("append-only");
    }

    @Test
    void anotherClinicCanNeitherSeeValidateNorAmend() {
        Clinic a = clinic(), b = clinic();
        Sample s = sample(a, new LinkedHashMap<>(Map.of("NA", test(a, "NA", "135", "145", null))));
        String id = enter(a.tech(), s, Map.of("NA", "140")).get("NA");

        List<Map<String, Object>> bQueue = (List<Map<String, Object>>) exchange("/v1/lab/validation", HttpMethod.GET, authed(b.pathologist()), Map.class)
                .getBody().get("samples");
        assertThat(bQueue).noneMatch(x -> s.id().equals(x.get("sampleId")));
        assertThat(validate(b.pathologist(), s, List.of(id), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(validate(a.pathologist(), s, List.of(id), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(amend(b.pathologist(), id, "141", "wrong clinic").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/validation?view=released", HttpMethod.GET, authed(b.pathologist()), String.class).getBody()).doesNotContain(id);
        // RLS: b's tenant sees none of a's versions even when it asks for a's tenant id
        assertThat(one(b, "SELECT count(*) FROM lab_result_versions WHERE tenant_id = ?", Integer.class, a.t().id())).isZero();
        assertThat(one(a, "SELECT count(*) FROM lab_result_versions WHERE tenant_id = ?", Integer.class, a.t().id())).isEqualTo(1);
    }
}

package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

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
 * S28 QA of PHL-048 (independent of Phl048LabValidationApiTest). Test cases:
 * TC1 AC1 20 results awaiting; validating one sample releases all of its results (validator id + time) and none of the other sample's.
 * TC2 release before validation is impossible: an entered result stays hidden from the doctor, unreleased, unversioned, no event.
 * TC3 the PIN step-up is required on both POSTs (missing 400, wrong 422) and a refused call changes nothing.
 * TC4 without lab:validate (technician, doctor) the queue and both POSTs are 403 and nothing changes.
 * TC5 both POSTs are idempotent: a replay with the same key writes one version, one audit row, one event.
 * TC6 amending an unreleased result is 409 not-released.
 * TC7 amended twice: v3 is current, v1 and v2 are kept with their values and reasons.
 * TC8 lab_result_versions is append-only even for a superuser (UPDATE, DELETE, TRUNCATE refused by trigger).
 * TC9 cross-tenant: another clinic can neither see, validate, amend nor smuggle its result ids; RLS WITH CHECK refuses a foreign tenant_id.
 * TC10 audit rows (actor = pathologist) and outbox events are written and carry no PHI; nothing PHI reaches the log.
 * TC11 (D1) an amendment notifies the patient (and the ordering doctor).
 * TC12 (D2) a result corrected on entry before validation is still version 2 after its first amendment.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
@ExtendWith(OutputCaptureExtension.class)
class S28QaPhl048ValidationApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 600_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    private record Clinic(SeededTenant t, String owner, String ownerStaffId, String tech, String pathologist, UUID pathologistId, String doctor) {
    }

    private record Sample(String id, String orderId, String patientId, String patientName, String phone, Map<String, String> items) {
    }

    private String phone() {
        return "+9196" + (10000000 + SEQ.incrementAndGet());
    }

    private String staff(SeededTenant t, String role, ModuleGrant lab, UUID[] idOut) {
        ModuleGrant[] grants = Arrays.stream(MODULES).map(m -> "lab".equals(m) ? lab : fullGrant(m)).toArray(ModuleGrant[]::new);
        SeededStaff s = seedStaff(t, seedRole(t.id(), role, true, grants), role.toLowerCase() + SEQ.incrementAndGet() + "@qa48.test", phone(), false);
        if (idOut != null) idOut[0] = s.id();
        return loginAndGetAccessToken(s);
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@qa48.test", phone(), false);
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
        String name = "Qaphi Marker" + SEQ.incrementAndGet();
        String phone = phone();
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("name", name,
                "phone", phone, "dob", java.time.LocalDate.of(1955, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "male")), Map.class);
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
        return new Sample((String) s.get("sampleId"), orderId, patientId, name, phone, byCode);
    }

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
        Map<String, Object> body = new HashMap<>(Map.of("resultIds", resultIds));
        if (pin != null) body.put("pin", pin);
        return exchange("/v1/lab/samples/" + s.id() + "/validation", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> amend(String token, String resultId, String value, String reason, String pin) {
        Map<String, Object> body = new HashMap<>(Map.of("value", new BigDecimal(value), "reason", reason));
        if (pin != null) body.put("pin", pin);
        return exchange("/v1/lab/results/" + resultId + "/amendments", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }

    private int versions(Clinic c, String resultId) {
        return one(c, "SELECT count(*) FROM lab_result_versions WHERE tenant_id = ? AND result_id = ?::uuid", Integer.class, c.t().id(), resultId);
    }

    private int events(Clinic c, String type) {
        return one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = ?", Integer.class, c.t().id(), type);
    }

    private static String slug(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("type"));
    }

    /** One entered K result of a fresh sample, released by the pathologist. */
    private String releasedK(Clinic c, Sample s, String value) {
        String k = enter(c.tech(), s, Map.of("K", value)).get("K");
        assertThat(validate(c.pathologist(), s, List.of(k), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
        return k;
    }

    // TC1
    @Test
    void ac1_validatingOneSampleOfTwentyAwaitingReleasesAllItsResultsAndNoneOfTheOthers() {
        Clinic c = clinic();
        LinkedHashMap<String, String> tests = new LinkedHashMap<>();
        for (int i = 0; i < 10; i++) tests.put("T" + i, test(c, "T" + i, "1", "10", null));
        Sample a = sample(c, tests), b = sample(c, tests);
        Map<String, String> values = new LinkedHashMap<>();
        tests.keySet().forEach(k -> values.put(k, "5"));
        Map<String, String> aIds = enter(c.tech(), a, values), bIds = enter(c.tech(), b, values);
        List<Map<String, Object>> queue = (List<Map<String, Object>>) exchange("/v1/lab/validation", HttpMethod.GET, authed(c.pathologist()), Map.class)
                .getBody().get("samples");
        assertThat(queue.stream().mapToInt(x -> ((List<?>) x.get("results")).size()).sum()).as("20 results awaiting").isEqualTo(20);

        ResponseEntity<Map> ok = validate(c.pathologist(), a, List.copyOf(aIds.values()), STAFF_PIN);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat((List<String>) ok.getBody().get("resultIds")).containsExactlyInAnyOrderElementsOf(aIds.values());
        assertThat(one(c, "SELECT count(*) FROM lab_results WHERE tenant_id = ? AND sample_id = ?::uuid AND status = 'released' AND validated_by = ? "
                + "AND validated_at IS NOT NULL AND validated_at > now() - interval '5 minutes'", Integer.class, c.t().id(), a.id(), c.pathologistId())).isEqualTo(10);
        assertThat(one(c, "SELECT count(*) FROM lab_results WHERE tenant_id = ? AND sample_id = ?::uuid AND status = 'entered' AND validated_by IS NULL",
                Integer.class, c.t().id(), b.id())).isEqualTo(10);
        String left = exchange("/v1/lab/validation", HttpMethod.GET, authed(c.pathologist()), String.class).getBody();
        assertThat(left).contains(b.id()).doesNotContain(a.id());
        bIds.values().forEach(id -> assertThat(left).contains(id));
    }

    // TC2
    @Test
    void releaseBeforeValidationIsImpossible() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = enter(c.tech(), s, Map.of("K", "4.0")).get("K");
        // re-saving (the only write the entry screen has) keeps it entered
        enter(c.tech(), s, Map.of("K", "4.1"));
        assertThat(exchange("/v1/lab/results/" + k, HttpMethod.GET, authed(c.doctor()), Map.class).getStatusCode()).as("hidden from the doctor")
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(one(c, "SELECT status FROM lab_results WHERE tenant_id = ? AND id = ?::uuid", String.class, c.t().id(), k)).isEqualTo("entered");
        assertThat(one(c, "SELECT count(*) FROM lab_results WHERE tenant_id = ? AND id = ?::uuid AND (validated_by IS NOT NULL OR released_at IS NOT NULL)",
                Integer.class, c.t().id(), k)).isZero();
        assertThat(one(c, "SELECT status FROM lab_orders WHERE tenant_id = ? AND id = ?::uuid", String.class, c.t().id(), s.orderId())).isNotEqualTo("released");
        assertThat(versions(c, k)).isZero();
        assertThat(events(c, "lab.result.validated.v1")).isZero();
    }

    // TC3
    @Test
    void thePinStepUpIsRequiredOnBothPosts() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = enter(c.tech(), s, Map.of("K", "6.6")).get("K");
        assertThat(validate(c.pathologist(), s, List.of(k), null).getStatusCode()).as("no pin").isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> wrong = validate(c.pathologist(), s, List.of(k), "8765");
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(slug(wrong)).endsWith("pin-invalid");
        assertThat(one(c, "SELECT status FROM lab_results WHERE tenant_id = ? AND id = ?::uuid", String.class, c.t().id(), k)).isEqualTo("entered");

        assertThat(validate(c.pathologist(), s, List.of(k), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(amend(c.pathologist(), k, "4.6", "haemolysed", null).getStatusCode()).as("no pin").isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> wrongA = amend(c.pathologist(), k, "4.6", "haemolysed", "8765");
        assertThat(wrongA.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(slug(wrongA)).endsWith("pin-invalid");
        assertThat(one(c, "SELECT version FROM lab_results WHERE tenant_id = ? AND id = ?::uuid", Integer.class, c.t().id(), k)).isEqualTo(1);
        assertThat(versions(c, k)).isEqualTo(1);
        assertThat(events(c, "lab.result.amended.v1")).isZero();
    }

    // TC4
    @Test
    void withoutLabValidateTheQueueAndBothPostsAre403() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = enter(c.tech(), s, Map.of("K", "6.6")).get("K");
        for (String token : List.of(c.tech(), c.doctor())) {
            assertThat(exchange("/v1/lab/validation", HttpMethod.GET, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(validate(token, s, List.of(k), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(one(c, "SELECT status FROM lab_results WHERE tenant_id = ? AND id = ?::uuid", String.class, c.t().id(), k)).isEqualTo("entered");
        assertThat(validate(c.pathologist(), s, List.of(k), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (String token : List.of(c.tech(), c.doctor())) {
            assertThat(amend(token, k, "4.6", "haemolysed", STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(versions(c, k)).isEqualTo(1);
    }

    // TC5
    @Test
    void bothPostsAreIdempotentOnTheSameKey() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = enter(c.tech(), s, Map.of("K", "6.6")).get("K");
        String vKey = UUID.randomUUID().toString();
        Map<String, Object> vBody = Map.of("resultIds", List.of(k), "pin", STAFF_PIN);
        ResponseEntity<String> v1 = exchange("/v1/lab/samples/" + s.id() + "/validation", HttpMethod.POST,
                authedJsonBodyWithHeader(c.pathologist(), "Idempotency-Key", vKey, vBody), String.class);
        ResponseEntity<String> v2 = exchange("/v1/lab/samples/" + s.id() + "/validation", HttpMethod.POST,
                authedJsonBodyWithHeader(c.pathologist(), "Idempotency-Key", vKey, vBody), String.class);
        assertThat(v1.getStatusCode()).as(v1.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(v2.getStatusCode()).as(v2.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(v2.getBody()).isEqualTo(v1.getBody());
        assertThat(versions(c, k)).isEqualTo(1);
        assertThat(events(c, "lab.result.validated.v1")).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.results_validated'", Integer.class, c.t().id())).isEqualTo(1);

        String aKey = UUID.randomUUID().toString();
        Map<String, Object> aBody = Map.of("value", new BigDecimal("4.6"), "reason", "haemolysed", "pin", STAFF_PIN);
        ResponseEntity<String> a1 = exchange("/v1/lab/results/" + k + "/amendments", HttpMethod.POST,
                authedJsonBodyWithHeader(c.pathologist(), "Idempotency-Key", aKey, aBody), String.class);
        ResponseEntity<String> a2 = exchange("/v1/lab/results/" + k + "/amendments", HttpMethod.POST,
                authedJsonBodyWithHeader(c.pathologist(), "Idempotency-Key", aKey, aBody), String.class);
        assertThat(a1.getStatusCode()).as(a1.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(a2.getStatusCode()).as(a2.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(a2.getBody()).isEqualTo(a1.getBody()).contains("\"version\":2");
        assertThat(versions(c, k)).isEqualTo(2);
        assertThat(events(c, "lab.result.amended.v1")).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.result_amended'", Integer.class, c.t().id())).isEqualTo(1);
    }

    // TC6
    @Test
    void amendingAnUnreleasedResultIs409NotReleased() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = enter(c.tech(), s, Map.of("K", "6.6")).get("K");
        ResponseEntity<Map> r = amend(c.pathologist(), k, "4.6", "haemolysed", STAFF_PIN);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(r)).endsWith("not-released");
        assertThat(versions(c, k)).isZero();
        assertThat(one(c, "SELECT value_numeric FROM lab_results WHERE tenant_id = ? AND id = ?::uuid", BigDecimal.class, c.t().id(), k))
                .isEqualByComparingTo("6.6");
    }

    // TC7
    @Test
    void amendedTwiceV3IsCurrentAndV1V2AreKept() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = releasedK(c, s, "6.6");
        assertThat(amend(c.pathologist(), k, "4.6", "haemolysed", STAFF_PIN).getBody()).containsEntry("version", 2);
        ResponseEntity<Map> third = amend(c.pathologist(), k, "4.8", "transcription error", STAFF_PIN);
        assertThat(third.getStatusCode()).as("%s", third.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(third.getBody()).containsEntry("version", 3);
        Map<String, Object> cur = exchange("/v1/lab/results/" + k, HttpMethod.GET, authed(c.doctor()), Map.class).getBody();
        assertThat(cur).containsEntry("status", "amended");
        assertThat(new BigDecimal(String.valueOf(cur.get("value")))).isEqualByComparingTo("4.8");
        assertThat(one(c, "SELECT version FROM lab_results WHERE tenant_id = ? AND id = ?::uuid", Integer.class, c.t().id(), k)).isEqualTo(3);
        List<Map<String, Object>> v = inTenantTx(c.t().id(), () -> jdbc.queryForList(
                "SELECT version, value_numeric, reason FROM lab_result_versions WHERE tenant_id = ? AND result_id = ?::uuid ORDER BY version", c.t().id(), k));
        assertThat(v).extracting(x -> x.get("version")).containsExactly(1, 2, 3);
        assertThat((BigDecimal) v.get(0).get("value_numeric")).isEqualByComparingTo("6.6");
        assertThat((BigDecimal) v.get(1).get("value_numeric")).isEqualByComparingTo("4.6");
        assertThat((BigDecimal) v.get(2).get("value_numeric")).isEqualByComparingTo("4.8");
        assertThat(v.get(1).get("reason")).isEqualTo("haemolysed");
        assertThat(v.get(2).get("reason")).isEqualTo("transcription error");
        assertThat(events(c, "lab.result.amended.v1")).isEqualTo(2);
    }

    // TC8
    @Test
    void versionRowsAreAppendOnlyEvenForASuperuser() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = releasedK(c, s, "6.6");
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        assertThatThrownBy(() -> su.update("UPDATE lab_result_versions SET value_numeric = 1 WHERE result_id = ?::uuid", k)).hasMessageContaining("append-only");
        assertThatThrownBy(() -> su.update("DELETE FROM lab_result_versions WHERE result_id = ?::uuid", k)).hasMessageContaining("append-only");
        assertTruncateRefusedByTrigger("TRUNCATE lab_result_versions", "append-only");
        assertThat(versions(c, k)).isEqualTo(1);
    }

    // TC9
    @Test
    void anotherClinicCannotSeeValidateAmendOrSmuggleResultIds() {
        Clinic a = clinic(), b = clinic();
        Sample sa = sample(a, new LinkedHashMap<>(Map.of("K", test(a, "K", "3.5", "5.1", "6.5"))));
        String ka = enter(a.tech(), sa, Map.of("K", "6.6")).get("K");
        Sample sb = sample(b, new LinkedHashMap<>(Map.of("K", test(b, "K", "3.5", "5.1", "6.5"))));
        enter(b.tech(), sb, Map.of("K", "4.0"));

        assertThat(exchange("/v1/lab/validation", HttpMethod.GET, authed(b.pathologist()), String.class).getBody()).doesNotContain(ka).doesNotContain(sa.id());
        assertThat(validate(b.pathologist(), sa, List.of(ka), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> smuggled = validate(b.pathologist(), sb, List.of(ka), STAFF_PIN);
        assertThat(smuggled.getStatusCode()).as("a's result id on b's sample").isEqualTo(HttpStatus.CONFLICT);
        assertThat(one(a, "SELECT status FROM lab_results WHERE tenant_id = ? AND id = ?::uuid", String.class, a.t().id(), ka)).isEqualTo("entered");

        assertThat(validate(a.pathologist(), sa, List.of(ka), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(amend(b.pathologist(), ka, "4.6", "wrong clinic", STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/results/" + ka, HttpMethod.GET, authed(b.doctor()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(versions(a, ka)).isEqualTo(1);
        // RLS WITH CHECK: b's session cannot write a version row for a's tenant
        assertThatThrownBy(() -> inTenantTx(b.t().id(), () -> jdbc.update("INSERT INTO lab_result_versions (tenant_id, result_id, version, value_numeric, changed_by) "
                + "VALUES (?, ?::uuid, 9, 1, ?)", a.t().id(), ka, a.pathologistId()))).hasStackTraceContaining("row-level security");
        assertThat(versions(a, ka)).isEqualTo(1);
    }

    // TC10
    @Test
    void auditAndOutboxAreWrittenAndNothingPhiLeaksToEventsOrLogs(CapturedOutput output) {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = releasedK(c, s, "6.617");
        String reason = "haemolysed qamarker" + SEQ.incrementAndGet();
        assertThat(amend(c.pathologist(), k, "4.613", reason, STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.results_validated' AND entity_id = ?::uuid AND actor_id = ?",
                Integer.class, c.t().id(), s.id(), c.pathologistId())).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.result_amended' AND entity_id = ?::uuid AND actor_id = ? "
                + "AND before->>'version' = '1' AND after->>'version' = '2'", Integer.class, c.t().id(), k, c.pathologistId())).isEqualTo(1);
        String audits = one(c, "SELECT string_agg(coalesce(before::text, '') || coalesce(after::text, ''), ' ') FROM audit_log WHERE tenant_id = ? "
                + "AND action IN ('lab.results_validated', 'lab.result_amended')", String.class, c.t().id());
        assertThat(audits).doesNotContain("6.617").doesNotContain("4.613").doesNotContain(s.patientName()).doesNotContain(s.phone());

        String envs = one(c, "SELECT string_agg(envelope::text, ' ') FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' IN "
                + "('lab.result.validated.v1', 'lab.result.amended.v1')", String.class, c.t().id());
        assertThat(envs).contains("lab.result.validated.v1").contains("lab.result.amended.v1").contains(s.orderId()).contains(k);
        assertThat(envs).doesNotContain("6.617").doesNotContain("4.613").doesNotContain(reason).doesNotContain(s.patientName())
                .doesNotContain(s.phone()).doesNotContain(s.patientId());

        assertThat(output.getAll()).doesNotContain("6.617").doesNotContain("4.613").doesNotContain(reason).doesNotContain(s.patientName())
                .doesNotContain(s.phone());
    }

    // TC11 / D1
    @Test
    @Disabled("PHL-048-D1 open")
    void anAmendmentNotifiesThePatientAndTheOrderingDoctor() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = releasedK(c, s, "6.6");
        int before = one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND recipient_patient_id = ?::uuid",
                Integer.class, c.t().id(), s.patientId());
        assertThat(amend(c.pathologist(), k, "4.6", "haemolysed", STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND recipient_patient_id = ?::uuid",
                Integer.class, c.t().id(), s.patientId())).as("the patient is told of the amended result").isGreaterThan(before);
    }

    // TC12 / D2
    @Test
    @Disabled("PHL-048-D2 open")
    void aResultCorrectedOnEntryIsStillVersion2AfterItsFirstAmendment() {
        Clinic c = clinic();
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", test(c, "K", "3.5", "5.1", "6.5"))));
        String k = enter(c.tech(), s, Map.of("K", "6.5")).get("K");
        enter(c.tech(), s, Map.of("K", "6.6")); // a correction before validation
        assertThat(validate(c.pathologist(), s, List.of(k), STAFF_PIN).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> a = amend(c.pathologist(), k, "4.6", "haemolysed", STAFF_PIN);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(a.getBody()).as("AC3: the first amendment of a released result is version 2").containsEntry("version", 2);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT version FROM lab_result_versions WHERE tenant_id = ? AND result_id = ?::uuid "
                + "ORDER BY version", Integer.class, c.t().id(), k))).containsExactly(1, 2);
    }
}

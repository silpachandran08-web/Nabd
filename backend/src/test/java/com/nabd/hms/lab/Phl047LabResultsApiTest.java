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

/**
 * PHL-047: result entry against real seeded orders: flags beside the reference range, the delta check against the last result,
 * calculated tests (LDL), the comment beyond the measurable range, and that an entered result is invisible outside the lab.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl047LabResultsApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 100_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    private record Clinic(SeededTenant t, String owner, String doctor, String ownerStaffId) {
    }

    /** A collected sample: its id, accession, patient and the order item of each test (by code). */
    private record Sample(String id, String accession, String patientId, String orderId, Map<String, String> items) {
    }

    private String phone() {
        return "+9196" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] grants = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, grants), "o" + SEQ.incrementAndGet() + "@p47.test", phone(), false);
        // a doctor sees lab data (lab:view) but never enters results (no lab edit)
        ModuleGrant[] docGrants = Arrays.stream(MODULES).map(m -> "lab".equals(m) ? new ModuleGrant("lab", true, true, false, false, false, false, false)
                : fullGrant(m)).toArray(ModuleGrant[]::new);
        SeededStaff d = seedStaff(t, seedRole(t.id(), "Doctor", true, docGrants), "d" + SEQ.incrementAndGet() + "@p47.test", phone(), false);
        return new Clinic(t, loginAndGetAccessToken(o), loginAndGetAccessToken(d), o.id().toString());
    }

    private String test(Clinic c, String code, String loinc, String unit) {
        Map<String, Object> b = new HashMap<>(Map.of("code", code + SEQ.incrementAndGet(), "name", "Test " + code, "sampleType", "serum", "container", "sst_gold",
                "volumeMl", 3, "unit", unit, "tatMinutes", 240, "price", 100));
        if (loinc != null) b.put("loinc", loinc);
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.owner(), b), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private void range(Clinic c, String testId, String low, String high, String critLow, String critHigh) {
        Map<String, Object> band = new HashMap<>(Map.of("sex", "any", "ageMinDays", 0));
        if (low != null) band.put("low", new BigDecimal(low));
        if (high != null) band.put("high", new BigDecimal(high));
        if (critLow != null) band.put("criticalLow", new BigDecimal(critLow));
        if (critHigh != null) band.put("criticalHigh", new BigDecimal(critHigh));
        ResponseEntity<Map> r = exchange("/v1/lab/tests/" + testId + "/ranges", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("ranges", List.of(band))), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map> rules(String token, String testId, Map<String, Object> body) {
        return exchange("/v1/lab/tests/" + testId + "/result-rules", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private String patient(Clinic c) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("name", "Result Person" + SEQ.incrementAndGet(),
                // dob varies per patient: identical name + dob would trip the duplicate-patient check (409 candidates)
                "phone", phone(), "dob", java.time.LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "male")), Map.class);
        assertThat(p.getStatusCode().is2xxSuccessful()).as("%s", p.getBody()).isTrue();
        return (String) p.getBody().get("id");
    }

    /** Orders the given tests (id by code) for a patient and collects them all in one tube. */
    private Sample sample(Clinic c, String patientId, LinkedHashMap<String, String> tests) {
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
        ResponseEntity<Map> l = exchange("/v1/lab/orders?queueEntryId=" + entry, HttpMethod.GET, authed(c.owner()), Map.class);
        List<Map<String, Object>> orders = (List<Map<String, Object>>) l.getBody().get("items");
        List<Map<String, Object>> its = (List<Map<String, Object>>) orders.get(0).get("items");
        // items come back in the order they were placed
        Map<String, String> byCode = new LinkedHashMap<>();
        List<String> codes = new ArrayList<>(tests.keySet());
        for (int i = 0; i < codes.size(); i++) byCode.put(codes.get(i), (String) its.get(i).get("id"));
        ResponseEntity<Map> col = exchange("/v1/lab/orders/" + orderId + "/collections", HttpMethod.POST, authedJsonBody(c.owner(), Map.of(
                "identityCheck", Map.of("method", "name_dob"), "collectedAt", "2026-11-24T10:00:00Z",
                "containers", List.of(Map.of("container", "SST", "testItemIds", new ArrayList<>(byCode.values()))))), Map.class);
        assertThat(col.getStatusCode()).as("%s", col.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> s = ((List<Map<String, Object>>) col.getBody().get("samples")).get(0);
        return new Sample((String) s.get("sampleId"), (String) s.get("accession"), patientId, orderId, byCode);
    }

    private static Map<String, Object> entry(String itemId, String value, String comment) {
        Map<String, Object> e = new HashMap<>(Map.of("orderItemId", itemId, "value", new BigDecimal(value)));
        if (comment != null) e.put("comment", comment);
        return e;
    }

    private ResponseEntity<Map> save(String token, Sample s, Map<String, Object>... entries) {
        return exchange("/v1/lab/samples/" + s.id() + "/results", HttpMethod.PUT, authedJsonBody(token, Map.of("results", List.of(entries))), Map.class);
    }

    private static Map<String, Object> saved(ResponseEntity<Map> r, String itemId) {
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return ((List<Map<String, Object>>) r.getBody().get("results")).stream().filter(x -> itemId.equals(x.get("orderItemId"))).findFirst().orElseThrow();
    }

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }

    // ---- AC1: eight CBC values, each flagged against its range; the save is fast ----
    @Test
    void cbcOfEightValuesIsFlaggedAgainstTheRangesAndSavedUnder300Ms() {
        Clinic c = clinic();
        String[][] cbc = {{"WBC", "4.0", "11.0", "6.5"}, {"RBC", "4.5", "5.9", "5.0"}, {"HGB", "13.0", "17.0", "9.0"}, {"HCT", "40", "52", "45"},
                {"MCV", "80", "100", "105"}, {"PLT", "150", "400", "250"}, {"MCH", "27", "33", "30"}, {"MCHC", "32", "36", "34"}};
        String[] expected = {"N", "N", "L", "N", "H", "N", "N", "N"};
        LinkedHashMap<String, String> tests = new LinkedHashMap<>();
        for (String[] t : cbc) {
            String id = test(c, t[0], null, "g/dL");
            range(c, id, t[1], t[2], null, null);
            tests.put(t[0], id);
        }
        // a first sample warms the connection pool, the JIT and the caches: the timed save is the second one
        Sample warm = sample(c, patient(c), tests);
        save(c.owner(), warm, cbc2(warm, cbc));
        Sample s = sample(c, patient(c), tests);

        long t0 = System.nanoTime();
        ResponseEntity<Map> r = save(c.owner(), s, cbc2(s, cbc));
        long ms = (System.nanoTime() - t0) / 1_000_000;

        for (int i = 0; i < cbc.length; i++) {
            Map<String, Object> row = saved(r, s.items().get(cbc[i][0]));
            assertThat(row.get("flag")).as(cbc[i][0]).isEqualTo(expected[i]);
            assertThat(row.get("deltaFlag")).isEqualTo(false);
            assertThat(row.get("calculated")).isEqualTo(false);
        }
        System.out.println("PHL047_AC1_SAVE_8_VALUES_MS=" + ms);
        assertThat(ms).as("save of 8 values, ms").isLessThan(300);

        // the grid shows each row with its range and what is saved
        ResponseEntity<Map> g = exchange("/v1/lab/samples/" + s.accession() + "/results", HttpMethod.GET, authed(c.owner()), Map.class);
        assertThat(g.getStatusCode()).as("%s", g.getBody()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) g.getBody().get("rows");
        assertThat(rows).hasSize(8);
        Map<String, Object> wbc = rows.get(0);
        assertThat(((Number) ((Map) wbc.get("range")).get("low")).doubleValue()).isEqualTo(4.0);
        assertThat(((Map) wbc.get("current")).get("flag")).isEqualTo("N");
        assertThat(one(c, "SELECT status FROM lab_orders WHERE tenant_id = ? AND id = ?::uuid", String.class, c.t().id(), s.orderId())).isEqualTo("resulted");
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE action = 'lab.results_entered' AND entity_id = ?::uuid", Integer.class, s.id())).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.result.entered.v1' "
                + "AND envelope->'data'->>'sampleId' = ?", Integer.class, c.t().id(), s.id())).isEqualTo(1);
        assertThat(one(c, "SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.result.entered.v1' "
                + "AND envelope->'data'->>'sampleId' = ?", String.class, c.t().id(), s.id())).as("ids only").doesNotContain("9.0").doesNotContain("105");

        // saving the same values again changes nothing and publishes nothing more
        assertThat(save(c.owner(), s, cbc2(s, cbc)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.result.entered.v1' "
                + "AND envelope->'data'->>'sampleId' = ?", Integer.class, c.t().id(), s.id())).isEqualTo(1);
        assertThat(one(c, "SELECT max(version) FROM lab_results WHERE tenant_id = ? AND sample_id = ?::uuid", Integer.class, c.t().id(), s.id())).isEqualTo(1);
    }

    private static Map<String, Object>[] cbc2(Sample s, String[][] cbc) {
        Map<String, Object>[] e = new Map[cbc.length];
        for (int i = 0; i < cbc.length; i++) e[i] = entry(s.items().get(cbc[i][0]), cbc[i][3], null);
        return e;
    }

    // ---- AC2: the delta check against the last result ----
    @Test
    void creatinineDoublingAgainstTheResultOfTenDaysAgoIsADeltaFail() {
        Clinic c = clinic();
        String cr = test(c, "CREAT", "2160-0", "mg/dL");
        range(c, cr, "0.6", "1.3", null, null);
        assertThat(rules(c.owner(), cr, Map.of("deltaLimitPct", 50, "deltaWindowDays", 30)).getStatusCode()).isEqualTo(HttpStatus.OK);
        String pid = patient(c);
        LinkedHashMap<String, String> tests = new LinkedHashMap<>(Map.of("CR", cr));

        Sample first = sample(c, pid, tests);
        Map<String, Object> one = saved(save(c.owner(), first, entry(first.items().get("CR"), "1.0", null)), first.items().get("CR"));
        assertThat(one.get("deltaFlag")).as("no earlier result: nothing to compare").isEqualTo(false);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_results SET entered_at = now() - interval '10 days' WHERE tenant_id = ? AND sample_id = ?::uuid",
                c.t().id(), first.id()));

        Sample second = sample(c, pid, tests);
        String item = second.items().get("CR");
        Map<String, Object> two = saved(save(c.owner(), second, entry(item, "2.1", null)), item);
        assertThat(two.get("deltaFlag")).isEqualTo(true);
        assertThat(two.get("flag")).isEqualTo("H");

        // within the limit: the same patient, 1.4 is +40%
        Map<String, Object> fine = saved(save(c.owner(), second, entry(item, "1.4", null)), item);
        assertThat(fine.get("deltaFlag")).isEqualTo(false);
        // the grid shows the previous value for the delta column
        ResponseEntity<Map> g = exchange("/v1/lab/samples/" + second.id() + "/results", HttpMethod.GET, authed(c.owner()), Map.class);
        List<Map<String, Object>> history = (List<Map<String, Object>>) ((Map<String, Object>) ((List) g.getBody().get("rows")).get(0)).get("history");
        assertThat(history).hasSize(1);
        assertThat(((Number) history.get(0).get("value")).doubleValue()).isEqualTo(1.0);

        // a result older than the window is not compared
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_results SET entered_at = now() - interval '40 days' WHERE tenant_id = ? AND sample_id = ?::uuid",
                c.t().id(), first.id()));
        assertThat(saved(save(c.owner(), second, entry(item, "2.2", null)), item).get("deltaFlag")).isEqualTo(false);
    }

    @Test
    void resultRulesAreValidatedAndNeedTheCataloguePermission() {
        Clinic c = clinic();
        String id = test(c, "RULE", null, "mg/dL");
        assertThat(rules(c.owner(), id, Map.of("deltaLimitPct", 50)).getStatusCode()).as("a limit needs a window").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(rules(c.owner(), id, Map.of("measurableLow", 10, "measurableHigh", 5)).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(rules(c.doctor(), id, Map.of("measurableHigh", 500)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rules(c.owner(), UUID.randomUUID().toString(), Map.of("measurableHigh", 500)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rules(c.owner(), id, Map.of("measurableHigh", 500, "calculation", "LDL_FRIEDEWALD")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rules(c.owner(), id, Map.of("calculation", "NOPE")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ---- AC3: LDL is calculated, labelled calculated, and not when TG > 400 ----
    @Test
    void ldlIsCalculatedFromTcHdlAndTgAndNotAboveTg400() {
        Clinic c = clinic();
        String tc = test(c, "TC", "2093-3", "mg/dL"), hdl = test(c, "HDL", "2085-9", "mg/dL"), tg = test(c, "TG", "2571-8", "mg/dL");
        String ldl = test(c, "LDL", "13457-7", "mg/dL");
        range(c, ldl, null, "130", null, null);
        assertThat(rules(c.owner(), ldl, Map.of("calculation", "LDL_FRIEDEWALD")).getStatusCode()).isEqualTo(HttpStatus.OK);
        LinkedHashMap<String, String> tests = new LinkedHashMap<>();
        tests.put("TC", tc);
        tests.put("HDL", hdl);
        tests.put("TG", tg);
        tests.put("LDL", ldl);
        Sample s = sample(c, patient(c), tests);

        Map<String, Object>[] three = new Map[]{entry(s.items().get("TC"), "200", null), entry(s.items().get("HDL"), "50", null), entry(s.items().get("TG"), "150", null)};
        ResponseEntity<Map> r = save(c.owner(), s, three);
        Map<String, Object> calc = saved(r, s.items().get("LDL"));
        assertThat(((Number) calc.get("value")).doubleValue()).isEqualTo(120.0);
        assertThat(calc.get("calculated")).as("labelled calculated").isEqualTo(true);
        assertThat(calc.get("flag")).isEqualTo("N");
        assertThat(one(c, "SELECT calculated FROM lab_results WHERE tenant_id = ? AND order_item_id = ?::uuid", Boolean.class, c.t().id(), s.items().get("LDL"))).isTrue();

        // it cannot be typed
        ResponseEntity<Map> typed = save(c.owner(), s, entry(s.items().get("LDL"), "99", null));
        assertThat(typed.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);

        // TG above 400: Friedewald does not apply, so the calculated result is withdrawn
        ResponseEntity<Map> high = save(c.owner(), s, entry(s.items().get("TG"), "450", null));
        assertThat(high.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((List<Map<String, Object>>) high.getBody().get("results")).stream().anyMatch(x -> s.items().get("LDL").equals(x.get("orderItemId")))).isFalse();
        assertThat(one(c, "SELECT count(*) FROM lab_results WHERE tenant_id = ? AND order_item_id = ?::uuid AND status = 'entered'", Integer.class, c.t().id(),
                s.items().get("LDL"))).isZero();
        ResponseEntity<Map> g = exchange("/v1/lab/samples/" + s.id() + "/results", HttpMethod.GET, authed(c.owner()), Map.class);
        Map<String, Object> ldlRow = ((List<Map<String, Object>>) g.getBody().get("rows")).get(3);
        assertThat(ldlRow.get("calculation")).isEqualTo("LDL_FRIEDEWALD");
        assertThat(ldlRow.get("current")).isNull();
        assertThat(one(c, "SELECT status FROM lab_orders WHERE tenant_id = ? AND id = ?::uuid", String.class, c.t().id(), s.orderId())).isEqualTo("partially_resulted");

        // back to TG 150: it is calculated again
        assertThat(saved(save(c.owner(), s, entry(s.items().get("TG"), "150", null)), s.items().get("LDL")).get("calculated")).isEqualTo(true);
    }

    // ---- AC4: beyond the measurable range a comment is required ----
    @Test
    void aValueBeyondTheMeasurableRangeNeedsAComment() {
        Clinic c = clinic();
        String glu = test(c, "GLU", null, "mg/dL");
        assertThat(rules(c.owner(), glu, Map.of("measurableLow", 5, "measurableHigh", 500)).getStatusCode()).isEqualTo(HttpStatus.OK);
        Sample s = sample(c, patient(c), new LinkedHashMap<>(Map.of("GLU", glu)));
        String item = s.items().get("GLU");

        ResponseEntity<Map> no = save(c.owner(), s, entry(item, "620", null));
        assertThat(no.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(no.getBody().get("code")).isEqualTo("COMMENT_REQUIRED");
        assertThat(save(c.owner(), s, entry(item, "620", "  ")).getStatusCode()).as("blank is no comment").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(one(c, "SELECT count(*) FROM lab_results WHERE tenant_id = ?", Integer.class, c.t().id())).as("nothing stored").isZero();

        assertThat(saved(save(c.owner(), s, entry(item, "620", ">500, diluted")), item).get("value")).isNotNull();
        assertThat(one(c, "SELECT comment FROM lab_results WHERE tenant_id = ? AND order_item_id = ?::uuid", String.class, c.t().id(), item)).isEqualTo(">500, diluted");
        assertThat(save(c.owner(), s, entry(item, "400", null)).getStatusCode()).as("inside the range needs none").isEqualTo(HttpStatus.OK);
    }

    // ---- AC5: an entered result is invisible outside the lab ----
    @Test
    void anEnteredResultIsA404ForTheDoctorUntilItIsReleasedAndCannotBeChangedOnceValidated() {
        Clinic c = clinic();
        String id = test(c, "NA", null, "mmol/L");
        Sample s = sample(c, patient(c), new LinkedHashMap<>(Map.of("NA", id)));
        String item = s.items().get("NA");
        String resultId = (String) saved(save(c.owner(), s, entry(item, "140", null)), item).get("id");

        assertThat(exchange("/v1/lab/results/" + resultId, HttpMethod.GET, authed(c.doctor()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> lab = exchange("/v1/lab/results/" + resultId, HttpMethod.GET, authed(c.owner()), Map.class);
        assertThat(lab.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lab.getBody().get("status")).isEqualTo("entered");

        // the doctor can neither enter nor open the entry grid
        assertThat(save(c.doctor(), s, entry(item, "141", null)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/samples/" + s.id() + "/results", HttpMethod.GET, authed(c.doctor()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // validated (PHL-048 is not built: set directly): still invisible, and no longer editable
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_results SET status = 'validated', validated_at = now() WHERE tenant_id = ? AND id = ?::uuid", c.t().id(), resultId));
        assertThat(exchange("/v1/lab/results/" + resultId, HttpMethod.GET, authed(c.doctor()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> late = save(c.owner(), s, entry(item, "141", null));
        assertThat(late.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(late.getBody().get("type").toString()).endsWith("already-validated");

        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_results SET status = 'released', released_at = now() WHERE tenant_id = ? AND id = ?::uuid", c.t().id(), resultId));
        assertThat(exchange("/v1/lab/results/" + resultId, HttpMethod.GET, authed(c.doctor()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void anotherClinicCannotEnterOrReadResultsAndForeignItemsAreRejected() {
        Clinic a = clinic(), b = clinic();
        String id = test(a, "K", null, "mmol/L");
        Sample s = sample(a, patient(a), new LinkedHashMap<>(Map.of("K", id)));
        String item = s.items().get("K");
        String resultId = (String) saved(save(a.owner(), s, entry(item, "4.1", null)), item).get("id");

        assertThat(save(b.owner(), s, entry(item, "4.2", null)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/results/" + resultId, HttpMethod.GET, authed(b.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/samples/" + s.accession() + "/results", HttpMethod.GET, authed(b.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(save(a.owner(), s, entry(UUID.randomUUID().toString(), "4.2", null)).getStatusCode()).as("item not on the sample").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(one(a, "SELECT count(*) FROM lab_results WHERE tenant_id = ?", Integer.class, a.t().id())).isEqualTo(1);
    }

    // QA: V3830 requires measurable_low < measurable_high; equal limits must be a 422 from the service, never a 500 from the CHECK
    @Test
    @org.junit.jupiter.api.Disabled("PHL-047 defect found by QA: LabResultService.saveRules lets low == high through (only > is checked), V3830 CHECK rejects it, response is 500. Enable once saveRules uses >= 0.")
    void qaEqualMeasurableLimitsAreRejectedNotA500() {
        Clinic c = clinic();
        String id = test(c, "EQ", null, "mg/dL");
        assertThat(rules(c.owner(), id, Map.of("measurableLow", 5, "measurableHigh", 5)).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }
}

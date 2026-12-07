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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W17 QA-A, PHL-054: end to end. A rejected QC run must stop validation (409 qc-failed) of that analyte whoever validates, in whatever
 * order, until a corrective action AND a later passing run; other tenants and other analytes are unaffected; no other route releases.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class S17QaPhl054ApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 800_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    private record Clinic(SeededTenant t, String owner, String ownerStaffId, String tech, String pathologist, String qcOnly, String viewer) {
    }

    private record Sample(String id, String orderId, Map<String, String> items) {
    }

    private String phone() {
        return "+9197" + (10000000 + SEQ.incrementAndGet());
    }

    private String staff(SeededTenant t, String role, ModuleGrant lab) {
        ModuleGrant[] grants = Arrays.stream(MODULES).map(m -> "lab".equals(m) ? lab : fullGrant(m)).toArray(ModuleGrant[]::new);
        return loginAndGetAccessToken(seedStaff(t, seedRole(t.id(), role, true, grants), role.toLowerCase() + SEQ.incrementAndGet() + "@s17q.test", phone(), false));
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@s17q.test", phone(), false);
        String tech = staff(t, "Technician", new ModuleGrant("lab", true, false, true, false, false, false, false));
        String path = staff(t, "Pathologist", new ModuleGrant("lab", true, false, false, false, true, false, false));
        String viewer = staff(t, "Viewer", new ModuleGrant("lab", true, false, false, false, false, false, false));
        return new Clinic(t, loginAndGetAccessToken(o), o.id().toString(), tech, path, null, viewer);
    }

    private String test(Clinic c, String code) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("code", code + SEQ.incrementAndGet(),
                "name", "Test " + code, "sampleType", "serum", "container", "sst_gold", "volumeMl", 3, "unit", "mmol/L", "tatMinutes", 240, "price", 100)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("id");
        Map<String, Object> band = new HashMap<>(Map.of("sex", "any", "ageMinDays", 0, "low", new BigDecimal("1"), "high", new BigDecimal("500")));
        assertThat(exchange("/v1/lab/tests/" + id + "/ranges", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("ranges", List.of(band))), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return id;
    }

    private String lot(Clinic c, String... testIds) {
        List<Map<String, Object>> targets = new ArrayList<>();
        for (String id : testIds) targets.add(Map.of("testId", id, "level", 1, "mean", 100, "sd", 2));
        ResponseEntity<Map> r = exchange("/v1/lab/qc/lots", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("material", "Ctl", "lotNo", "L" + SEQ.incrementAndGet(), "targets", targets)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private ResponseEntity<Map> qc(String token, String lotId, String testId, double value, String analyser) {
        Map<String, Object> body = new HashMap<>(Map.of("lotId", lotId, "results", List.of(Map.of("testId", testId, "level", 1, "value", value))));
        if (analyser != null) body.put("analyserId", analyser);
        return exchange("/v1/lab/qc/runs", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private static String st(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) ((Map) ((List) r.getBody().get("evaluations")).get(0)).get("status");
    }

    /** two consecutive +2.25/+2.4 SD: 2-2s reject. Returns the rejecting run id. */
    private String reject(Clinic c, String lotId, String testId, String analyser) {
        st(qc(c.owner(), lotId, testId, 104.5, analyser));
        ResponseEntity<Map> r = qc(c.owner(), lotId, testId, 104.8, analyser);
        assertThat(st(r)).isEqualTo("reject");
        return (String) r.getBody().get("runId");
    }

    private Sample sample(Clinic c, LinkedHashMap<String, String> tests) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("name", "Qc Person" + SEQ.incrementAndGet(),
                "phone", phone(), "dob", java.time.LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "male")), Map.class);
        assertThat(p.getStatusCode().is2xxSuccessful()).as("%s", p.getBody()).isTrue();
        String patientId = (String) p.getBody().get("id");
        ResponseEntity<Map> q = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("patientId", patientId, "doctorId", c.ownerStaffId())), Map.class);
        String entry = (String) q.getBody().get("id");
        List<Map<String, Object>> items = new ArrayList<>();
        tests.values().forEach(id -> items.add(Map.of("testId", id)));
        ResponseEntity<Map> o = exchange("/v1/lab/orders", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("patientId", patientId, "queueEntryId", entry,
                "items", items, "priority", "routine", "destination", Map.of("kind", "inhouse"))), Map.class);
        assertThat(o.getStatusCode()).as("%s", o.getBody()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) o.getBody().get("orderId");
        List<Map<String, Object>> orders = (List<Map<String, Object>>) exchange("/v1/lab/orders?queueEntryId=" + entry, HttpMethod.GET, authed(c.owner()), Map.class).getBody().get("items");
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

    private ResponseEntity<Map> validate(String token, Sample s, List<String> ids) {
        return exchange("/v1/lab/samples/" + s.id() + "/validation", HttpMethod.POST, authedJsonBody(token, Map.of("resultIds", ids, "pin", STAFF_PIN)), Map.class);
    }

    private static String slug(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("type"));
    }

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }

    private String statusOf(Clinic c, String resultId) {
        return one(c, "SELECT status FROM lab_results WHERE tenant_id = ? AND id = ?::uuid", String.class, c.t().id(), resultId);
    }

    // ---- Q54-08/09/10/14: block scope, no bypass by role/bulk, lift needs action AND a passing run ----
    @Test
    void aRejectedRunBlocksThatAnalyteForEveryValidatorAndLiftsOnlyAfterActionAndPassingRun() {
        Clinic c = clinic();
        String k = test(c, "K"), na = test(c, "NA");
        String lot = lot(c, k);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", k, "NA", na)));
        Map<String, String> ids = enter(c.tech(), s, Map.of("K", "4.1", "NA", "140"));
        String runId = reject(c, lot, k, null);

        // bulk validate (K and NA together): the whole call is refused, nothing is released
        ResponseEntity<Map> bulk = validate(c.pathologist(), s, List.copyOf(ids.values()));
        assertThat(bulk.getStatusCode()).as("%s", bulk.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(bulk)).endsWith("qc-failed");
        assertThat(statusOf(c, ids.get("K"))).isEqualTo("entered");
        assertThat(statusOf(c, ids.get("NA"))).as("all-or-nothing").isEqualTo("entered");
        // another user and role (owner) is refused too
        assertThat(validate(c.owner(), s, List.of(ids.get("K"))).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // queue shows the state
        Map<String, Object> mine = ((List<Map<String, Object>>) exchange("/v1/lab/validation", HttpMethod.GET, authed(c.pathologist()), Map.class).getBody().get("samples"))
                .stream().filter(x -> s.id().equals(x.get("sampleId"))).findFirst().orElseThrow();
        Map<String, Object> kRow = ((List<Map<String, Object>>) mine.get("results")).stream().filter(x -> ids.get("K").equals(x.get("id"))).findFirst().orElseThrow();
        assertThat(kRow).containsEntry("qcStatus", "failed");
        // a result entered AFTER the rejection is blocked as well (gate is read at validation time)
        Sample later = sample(c, new LinkedHashMap<>(Map.of("K", k)));
        Map<String, String> laterIds = enter(c.tech(), later, Map.of("K", "4.3"));
        assertThat(validate(c.pathologist(), later, List.copyOf(laterIds.values())).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // the other analyte alone is released (scope is the analyte)
        assertThat(validate(c.pathologist(), s, List.of(ids.get("NA"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusOf(c, ids.get("NA"))).isEqualTo("released");
        // single-person mode does not open the gate for the person who entered it
        assertThat(exchange("/v1/lab/setup", HttpMethod.PUT, authedJsonBody(c.owner(), Map.of("singlePersonValidation", true)), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(validate(c.pathologist(), s, List.of(ids.get("K"))).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // passing run, no corrective action: still blocked
        assertThat(st(qc(c.owner(), lot, k, 100.1, null))).isEqualTo("accept");
        assertThat(validate(c.pathologist(), s, List.of(ids.get("K"))).getStatusCode()).as("pass without action").isEqualTo(HttpStatus.CONFLICT);
        // lab viewer cannot record the action
        assertThat(exchange("/v1/lab/qc/runs/" + runId + "/corrective-actions", HttpMethod.POST, authedJsonBody(c.viewer(), Map.of("action", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // action, no later passing run: still blocked
        assertThat(exchange("/v1/lab/qc/runs/" + runId + "/corrective-actions", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("action", "recalibrated")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(validate(c.pathologist(), s, List.of(ids.get("K"))).getStatusCode()).as("action without a later pass").isEqualTo(HttpStatus.CONFLICT);
        // a rejecting run after the action keeps it blocked
        // (history restarted: two new consecutive +2.25 SD give 2-2s again)
        st(qc(c.owner(), lot, k, 104.5, null));
        assertThat(st(qc(c.owner(), lot, k, 104.8, null))).isEqualTo("reject");
        assertThat(validate(c.pathologist(), s, List.of(ids.get("K"))).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // handle the second rejection, then a pass lifts both
        String open = one(c, "SELECT run_id::text FROM lab_qc_violations WHERE tenant_id = ? AND status = 'reject' AND resolved_at IS NULL AND corrective_action IS NULL LIMIT 1", String.class, c.t().id());
        assertThat(exchange("/v1/lab/qc/runs/" + open + "/corrective-actions", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("action", "new reagent")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(st(qc(c.owner(), lot, k, 99.9, null))).isEqualTo("accept");
        assertThat(validate(c.pathologist(), s, List.of(ids.get("K"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusOf(c, ids.get("K"))).isEqualTo("released");
        assertThat(one(c, "SELECT count(*) FROM lab_qc_runs WHERE tenant_id = ?", Integer.class, c.t().id())).as("history keeps every run").isEqualTo(6);
    }

    // ---- Q54-15: a passing run on another analyser must not lift a block (the block is per analyte) ----
    @Test
    void aPassOnAnotherAnalyserOrWithoutAnalyserDoesNotLiftTheBlock() {
        Clinic c = clinic();
        String k = test(c, "K");
        String lot = lot(c, k);
        String x = java.util.UUID.randomUUID().toString(), y = java.util.UUID.randomUUID().toString();
        String runId = reject(c, lot, k, x);
        assertThat(exchange("/v1/lab/qc/runs/" + runId + "/corrective-actions", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("action", "cal")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(st(qc(c.owner(), lot, k, 100, y))).isEqualTo("accept");
        assertThat(st(qc(c.owner(), lot, k, 100, null))).isEqualTo("accept");
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", k)));
        Map<String, String> ids = enter(c.tech(), s, Map.of("K", "4.1"));
        assertThat(validate(c.pathologist(), s, List.copyOf(ids.values())).getStatusCode()).as("analyser X still unresolved").isEqualTo(HttpStatus.CONFLICT);
        assertThat(st(qc(c.owner(), lot, k, 100, x))).isEqualTo("accept");
        assertThat(validate(c.pathologist(), s, List.copyOf(ids.values())).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ---- Q54-12: another clinic's QC state never reaches this clinic; foreign ids are 404 ----
    @Test
    void crossTenantIsolation() {
        Clinic a = clinic(), b = clinic();
        String ka = test(a, "K"), kb = test(b, "K");
        String lotA = lot(a, ka), lotB = lot(b, kb);
        String runA = reject(a, lotA, ka, null);
        // B has the same analyte name and a passing history: B validates freely
        assertThat(st(qc(b.owner(), lotB, kb, 100, null))).isEqualTo("accept");
        Sample sb = sample(b, new LinkedHashMap<>(Map.of("K", kb)));
        Map<String, String> idsB = enter(b.tech(), sb, Map.of("K", "4.1"));
        assertThat(validate(b.pathologist(), sb, List.copyOf(idsB.values())).getStatusCode()).isEqualTo(HttpStatus.OK);
        // B cannot touch A's objects
        assertThat(exchange("/v1/lab/qc/runs/" + runA + "/corrective-actions", HttpMethod.POST, authedJsonBody(b.owner(), Map.of("action", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(qc(b.owner(), lotA, ka, 100, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> lotWithForeignTest = exchange("/v1/lab/qc/lots", HttpMethod.POST, authedJsonBody(b.owner(), Map.of("material", "M", "lotNo", "X" + SEQ.incrementAndGet(),
                "targets", List.of(Map.of("testId", ka, "level", 1, "mean", 1, "sd", 1)))), Map.class);
        assertThat(lotWithForeignTest.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<List> viol = exchange("/v1/lab/qc/violations?open=false", HttpMethod.GET, authed(b.owner()), List.class);
        assertThat(viol.getBody()).isEmpty();
        assertThat(((List) exchange("/v1/lab/qc/violations", HttpMethod.GET, authed(a.owner()), List.class).getBody())).hasSize(1);
        assertThat(((List) exchange("/v1/lab/qc/lots", HttpMethod.GET, authed(b.owner()), List.class).getBody())).hasSize(1);
        // and A is still blocked
        Sample sa = sample(a, new LinkedHashMap<>(Map.of("K", ka)));
        Map<String, String> idsA = enter(a.tech(), sa, Map.of("K", "4.1"));
        assertThat(validate(a.pathologist(), sa, List.copyOf(idsA.values())).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // ---- Q54-13: probe the one other writer of a visible result: amendment ----
    @Test
    void amendmentOfAReleasedResultWhileTheAnalyteIsInQcFailure() {
        Clinic c = clinic();
        String k = test(c, "K");
        String lot = lot(c, k);
        Sample s = sample(c, new LinkedHashMap<>(Map.of("K", k)));
        Map<String, String> ids = enter(c.tech(), s, Map.of("K", "4.1"));
        assertThat(validate(c.pathologist(), s, List.copyOf(ids.values())).getStatusCode()).isEqualTo(HttpStatus.OK);
        reject(c, lot, k, null);
        ResponseEntity<Map> amend = exchange("/v1/lab/results/" + ids.get("K") + "/amendments", HttpMethod.POST,
                authedJsonBody(c.pathologist(), Map.of("value", new BigDecimal("4.6"), "reason", "typo", "pin", STAFF_PIN)), Map.class);
        // expected by the story: no result of a failed analyte is released while the rejection is unresolved
        assertThat(amend.getStatusCode()).as("amend during unresolved QC rejection: %s", amend.getBody()).isEqualTo(HttpStatus.CONFLICT);
    }

    // ---- after the fix, a warn-level confirming run lifts the block (observation: +2.9 SD is a warning, not a rejection) ----
    @Test
    void aConfirmingRunAtPlus2Point9SdAfterTheActionLiftsTheBlock() {
        Clinic c = clinic();
        String k = test(c, "K");
        String lot = lot(c, k);
        String runId = reject(c, lot, k, null);
        exchange("/v1/lab/qc/runs/" + runId + "/corrective-actions", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("action", "cal")), Map.class);
        String s = st(qc(c.owner(), lot, k, 105.8, null)); // +2.9 SD
        Sample smp = sample(c, new LinkedHashMap<>(Map.of("K", k)));
        Map<String, String> ids = enter(c.tech(), smp, Map.of("K", "4.1"));
        ResponseEntity<Map> v = validate(c.pathologist(), smp, List.copyOf(ids.values()));
        // record what the system does: a +2.9 SD confirming run is "warn" and releases the block
        assertThat(s).isEqualTo("warn");
        assertThat(v.getStatusCode()).as("documented behaviour (QA observation O1)").isEqualTo(HttpStatus.OK);
    }

    // ---- Q54-16/17/18: input errors are 4xx, replay with the same Idempotency-Key is one run, parallel entries serialise ----
    @Test
    void errorsReplayAndParallelEntries() {
        Clinic c = clinic();
        String k = test(c, "K");
        String lot = lot(c, k);
        assertThat(exchange("/v1/lab/qc/runs", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("lotId", lot, "results", List.of())), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/lab/qc/runs", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("lotId", java.util.UUID.randomUUID().toString(),
                "results", List.of(Map.of("testId", k, "level", 1, "value", 1)))), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/qc/runs", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("lotId", lot,
                "results", List.of(Map.of("testId", k, "level", 1, "value", 1), Map.of("testId", k, "level", 1, "value", 2)))), Map.class).getStatusCode()).as("same level twice").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/lab/qc/lots", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("material", "M", "lotNo", "Z" + SEQ.incrementAndGet(),
                "targets", List.of(Map.of("testId", k, "level", 1, "mean", 100, "sd", 0)))), Map.class).getStatusCode()).as("sd 0").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/lab/qc/lots", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("material", "M", "lotNo", "Y" + SEQ.incrementAndGet(),
                "targets", List.of(Map.of("testId", k, "level", 4, "mean", 100, "sd", 1)))), Map.class).getStatusCode()).as("level 4").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/lab/qc/summary?month=notamonth", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode().is4xxClientError()).as("bad month is 4xx").isTrue();
        assertThat(exchange("/v1/lab/qc/charts?testId=" + k + "&lotId=" + lot + "&from=2020-01-01&to=2026-01-01", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/lab/qc/runs", HttpMethod.POST, jsonBody(Map.of("lotId", lot)), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        Map<String, Object> body = Map.of("lotId", lot, "results", List.of(Map.of("testId", k, "level", 1, "value", 101)));
        String key = java.util.UUID.randomUUID().toString();
        ResponseEntity<Map> r1 = exchange("/v1/lab/qc/runs", HttpMethod.POST, authedJsonBodyWithHeader(c.owner(), "Idempotency-Key", key, body), Map.class);
        ResponseEntity<Map> r2 = exchange("/v1/lab/qc/runs", HttpMethod.POST, authedJsonBodyWithHeader(c.owner(), "Idempotency-Key", key, body), Map.class);
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r2.getBody().get("runId")).isEqualTo(r1.getBody().get("runId"));
        assertThat(one(c, "SELECT count(*) FROM lab_qc_runs WHERE tenant_id = ?", Integer.class, c.t().id())).isEqualTo(1);

        // two parallel +2.25 SD entries: serialised per stream, so exactly one is the second of the pair
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<ResponseEntity<Map>>> f = new ArrayList<>();
            for (int i = 0; i < 2; i++) f.add(pool.submit(() -> qc(c.owner(), lot, k, 104.5, null)));
            int rejects = 0;
            for (Future<ResponseEntity<Map>> x : f) if ("reject".equals(st(x.get()))) rejects++;
            assertThat(rejects).as("exactly one rejection in the pair").isEqualTo(1);
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            pool.shutdownNow();
        }
        assertThat(one(c, "SELECT count(*) FROM lab_qc_violations WHERE tenant_id = ? AND status = 'reject'", Integer.class, c.t().id())).isEqualTo(1);
    }
}

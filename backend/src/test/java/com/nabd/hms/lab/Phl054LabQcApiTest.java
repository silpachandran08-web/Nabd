package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PHL-054: a QC run is checked with the Westgard multirule; a rejected run blocks validation of that analyte (LabQcGate; the 409 is
 * covered by LabValidationQcTest) until a corrective action is recorded and a later run passes; history keeps both runs.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl054LabQcApiTest extends ApiTestBase {

    @Autowired
    private LabQcGate gate;

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 700_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    private record Clinic(SeededTenant t, String owner, String viewer, String testId, String lotId) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@p54.test", "+9197" + (10000000 + SEQ.incrementAndGet()), false);
        // view only: no lab:qc
        ModuleGrant[] viewGrants = Arrays.stream(MODULES).map(m -> "lab".equals(m) ? new ModuleGrant("lab", true, false, false, false, false, false, false) : fullGrant(m)).toArray(ModuleGrant[]::new);
        SeededStaff v = seedStaff(t, seedRole(t.id(), "Viewer", false, viewGrants), "v" + SEQ.incrementAndGet() + "@p54.test", "+9197" + (10000000 + SEQ.incrementAndGet()), false);
        String owner = loginAndGetAccessToken(o);
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(owner, Map.of("code", "G" + SEQ.incrementAndGet(), "name", "Glucose",
                "sampleType", "serum", "container", "sst_gold", "volumeMl", 3, "unit", "mg/dL", "tatMinutes", 240, "price", 100)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String testId = (String) r.getBody().get("id");
        ResponseEntity<Map> lot = exchange("/v1/lab/qc/lots", HttpMethod.POST, authedJsonBody(owner, Map.of("material", "Multi-control", "lotNo", "L" + SEQ.incrementAndGet(),
                "targets", List.of(Map.of("testId", testId, "level", 1, "mean", 100, "sd", 2)))), Map.class);
        assertThat(lot.getStatusCode()).as("%s", lot.getBody()).isEqualTo(HttpStatus.CREATED);
        return new Clinic(t, owner, loginAndGetAccessToken(v), testId, (String) lot.getBody().get("id"));
    }

    private ResponseEntity<Map> run(Clinic c, double value) {
        return exchange("/v1/lab/qc/runs", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("lotId", c.lotId(),
                "results", List.of(Map.of("testId", c.testId(), "level", 1, "value", value)))), Map.class);
    }

    private String status(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) ((Map<String, Object>) ((List) r.getBody().get("evaluations")).get(0)).get("status");
    }

    private Map<UUID, String> gateOf(Clinic c) {
        return inTenantTx(c.t().id(), () -> gate.status(c.t().id(), List.of(UUID.fromString(c.testId()))));
    }

    @Test
    void twoConsecutiveValuesBeyond2SdRejectAndBlockUntilCorrectiveActionAndAPassingRun() {
        Clinic c = clinic();
        assertThat(gateOf(c)).as("no QC yet: not blocked, status none").isEmpty();
        assertThat(status(run(c, 104.5))).isEqualTo("warn"); // 2.25 SD: 1-2s
        assertThat(gateOf(c)).containsValue(LabQcGate.PASSED);
        ResponseEntity<Map> second = run(c, 104.8);
        assertThat(status(second)).isEqualTo("reject");
        assertThat(((Map) ((List) second.getBody().get("evaluations")).get(0)).get("rule")).isEqualTo("2-2s");
        assertThat(gateOf(c)).containsValue(LabQcGate.FAILED);
        String runId = (String) second.getBody().get("runId");
        assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.qc.run_rejected.v1' AND envelope->'data'->>'runId' = ?",
                Integer.class, c.t().id(), runId)).isEqualTo(1);

        // a passing run without a corrective action does not lift the block
        assertThat(status(run(c, 100.2))).isEqualTo("accept");
        assertThat(gateOf(c)).containsValue(LabQcGate.FAILED);

        ResponseEntity<Map> bad = exchange("/v1/lab/qc/runs/" + runId + "/corrective-actions", HttpMethod.POST, authedJsonBody(c.viewer(), Map.of("action", "recalibrated")), Map.class);
        assertThat(bad.getStatusCode()).as("no lab:qc").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/qc/runs/" + runId + "/corrective-actions", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("action", "recalibrated", "note", "new calibrator")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(gateOf(c)).as("corrective action alone does not lift it").containsValue(LabQcGate.FAILED);
        assertThat(status(run(c, 99.1))).isEqualTo("accept");
        assertThat(gateOf(c)).containsValue(LabQcGate.PASSED);

        assertThat(one(c, "SELECT count(*) FROM lab_qc_runs WHERE tenant_id = ?", Integer.class, c.t().id())).as("history keeps every run").isEqualTo(4);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE entity_id = ?::uuid AND action = 'lab.qc_corrective_action'", Integer.class, runId)).isEqualTo(1);
        ResponseEntity<Map> again = exchange("/v1/lab/qc/runs/" + runId + "/corrective-actions", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("action", "again")), Map.class);
        assertThat(again.getStatusCode()).as("nothing left to correct").isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void aSingleValueAt2Point5SdIsAWarningAndTheRunIsAccepted() {
        Clinic c = clinic();
        assertThat(status(run(c, 105))).isEqualTo("warn");
        assertThat(gateOf(c)).containsValue(LabQcGate.PASSED);
        assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.qc.run_rejected.v1'", Integer.class, c.t().id())).isZero();
    }

    @Test
    void theChartHasTargetsPointsAndMarkedViolations() {
        Clinic c = clinic();
        run(c, 104.5);
        run(c, 104.8);
        ResponseEntity<Map> r = exchange("/v1/lab/qc/charts?testId=" + c.testId() + "&lotId=" + c.lotId(), HttpMethod.GET, authed(c.owner()), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat((List) r.getBody().get("targets")).hasSize(1);
        List<Map<String, Object>> pts = (List<Map<String, Object>>) r.getBody().get("points");
        assertThat(pts).hasSize(2);
        assertThat(pts.get(1)).containsEntry("status", "reject");
        assertThat((List) pts.get(1).get("rules")).containsExactly("2-2s");
        assertThat(exchange("/v1/lab/qc/charts?testId=" + c.testId() + "&lotId=" + c.lotId(), HttpMethod.GET, authed(c.viewer()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void monthlySummaryGivesCvAndBiasAndExportsAPdf() {
        Clinic c = clinic();
        run(c, 98);
        run(c, 102);
        String month = java.time.YearMonth.now().toString();
        ResponseEntity<List> r = exchange("/v1/lab/qc/summary?month=" + month, HttpMethod.GET, authed(c.owner()), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> line = (Map<String, Object>) r.getBody().get(0);
        assertThat(((Number) line.get("n")).intValue()).isEqualTo(2);
        assertThat(((Number) line.get("biasPct")).doubleValue()).isZero();
        assertThat(((Number) line.get("cvPct")).doubleValue()).isGreaterThan(2.0);
        ResponseEntity<byte[]> pdf = exchange("/v1/lab/qc/summary/pdf?month=" + month, HttpMethod.GET, authed(c.owner()), byte[].class);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(new String(pdf.getBody(), java.nio.charset.StandardCharsets.ISO_8859_1)).startsWith("%PDF").contains("Monthly QC summary");
    }

    @Test
    void validationErrorsAndTenantIsolation() {
        Clinic a = clinic();
        Clinic b = clinic();
        assertThat(exchange("/v1/lab/qc/runs", HttpMethod.POST, authedJsonBody(a.owner(), Map.of("lotId", a.lotId(),
                "results", List.of(Map.of("testId", a.testId(), "level", 2, "value", 100)))), Map.class).getStatusCode()).as("no target for level 2").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/lab/qc/runs", HttpMethod.POST, authedJsonBody(b.owner(), Map.of("lotId", a.lotId(),
                "results", List.of(Map.of("testId", a.testId(), "level", 1, "value", 100)))), Map.class).getStatusCode()).as("other tenant's lot").isEqualTo(HttpStatus.NOT_FOUND);
        run(a, 104.5);
        assertThat(exchange("/v1/lab/qc/charts?testId=" + a.testId() + "&lotId=" + a.lotId(), HttpMethod.GET, authed(b.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(one(b, "SELECT count(*) FROM lab_qc_results", Integer.class)).as("RLS hides tenant A's QC rows").isZero();
        assertThat(inTenantTx(b.t().id(), () -> gate.status(b.t().id(), List.of(UUID.fromString(a.testId()))))).isEmpty();
    }

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }
}

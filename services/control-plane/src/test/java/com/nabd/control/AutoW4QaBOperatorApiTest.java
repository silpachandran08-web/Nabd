package com.nabd.control;

import com.nabd.control.Plt062ProvisioningSagaTest.FakeCell;
import com.nabd.control.provisioning.CellClient.CellException;
import com.nabd.control.provisioning.LifecycleApprovals;
import com.nabd.control.provisioning.OperatorProvisioningController;
import com.nabd.control.provisioning.ProvisioningSaga;
import com.nabd.control.router.LoginRouterProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Wave 4 QA-B PLT-062: the operator REST door under bad input, replay and look-alike operator ids. */
class AutoW4QaBOperatorApiTest extends ControlPlaneTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired ObjectMapper json;
    UUID operator;

    @BeforeAll
    void operator() {
        operator = UUID.randomUUID();
        superuser().update("INSERT INTO master.operators (id, name, email, role) VALUES (?, 'Op', ?, 'super_admin')", operator, "qab-" + operator + "@nabd.test");
    }

    private OperatorProvisioningController controller(FakeCell cell) {
        return new OperatorProvisioningController(new ProvisioningSaga(jdbc, json, cell), new LifecycleApprovals(jdbc, cell),
                new LoginRouterProperties(Map.of(), Map.of(), "router-token", 30));
    }

    private static final String BEARER = "Bearer router-token";

    private OperatorProvisioningController.CreateJob job(String slug) {
        return new OperatorProvisioningController.CreateJob(slug, "Clinic " + slug, "IN", "Asha Owner", slug + "@owner.test", "+919800000001",
                "Asia/Kolkata", "starter", "Brand " + slug, "clinic", null, null, null, null);
    }

    private int http(HttpMethod m, String path, String operatorHeader, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.set("Authorization", BEARER);
        h.setContentType(MediaType.APPLICATION_JSON);
        if (operatorHeader != null) h.set("X-Operator-Id", operatorHeader);
        return rest.exchange(path, m, new HttpEntity<>(body, h), String.class).getStatusCode().value();
    }

    private int refusal(Supplier<ResponseEntity<?>> call) {
        try {
            return call.get().getStatusCode().value();
        } catch (CellException e) {
            return e.status();
        }
    }

    // P07
    @Test
    void allSixRoutesRefuseAnonymousCallers() {
        UUID id = UUID.randomUUID();
        for (Object[] r : new Object[][] {{HttpMethod.POST, "/internal/v1/ops/provisioning-jobs"}, {HttpMethod.GET, "/internal/v1/ops/provisioning-jobs/" + id},
                {HttpMethod.POST, "/internal/v1/ops/provisioning-jobs/" + id + "/run"}, {HttpMethod.POST, "/internal/v1/ops/provisioning-jobs/" + id + "/retry"},
                {HttpMethod.POST, "/internal/v1/ops/tenants/" + id + "/lifecycle-requests"}, {HttpMethod.POST, "/internal/v1/ops/lifecycle-requests/" + id + "/approve"}}) {
            HttpHeaders h = new HttpHeaders();
            h.setContentType(MediaType.APPLICATION_JSON);
            int s = rest.exchange((String) r[1], (HttpMethod) r[0], new HttpEntity<>(r[0] == HttpMethod.POST ? new HashMap<>() : null, h), String.class).getStatusCode().value();
            assertEquals(401, s, r[1].toString());
        }
    }

    // P01, P06
    @Test
    void unknownIdsAre404NotA500() {
        UUID id = UUID.randomUUID();
        StringBuilder bad = new StringBuilder();
        String[][] c = {{"GET", "/provisioning-jobs/" + id, "404"}, {"POST", "/provisioning-jobs/" + id + "/run", "404"},
                {"POST", "/provisioning-jobs/" + id + "/retry", "404"}, {"POST", "/lifecycle-requests/" + id + "/approve", "404"},
                {"GET", "/provisioning-jobs/not-a-uuid", "400"}};
        for (String[] x : c) {
            int st = http(HttpMethod.valueOf(x[0]), "/internal/v1/ops" + x[1], x[1].contains("approve") ? "op-b" : null, x[0].equals("GET") ? null : new HashMap<>());
            if (st != Integer.parseInt(x[2])) bad.append(x[0]).append(' ').append(x[1]).append(" -> ").append(st).append("; ");
        }
        assertTrue(bad.length() == 0, "unexpected statuses: " + bad);
    }

    // P02
    @Test
    void badCreateBodiesAre4xxNotA500() {
        Map<String, Object> ok = new HashMap<>(Map.of("slug", "q" + UUID.randomUUID().toString().substring(0, 8), "name", "Clinic", "region", "IN", "ownerName", "Asha",
                "ownerEmail", "asha-" + UUID.randomUUID() + "@owner.test", "timezone", "Asia/Kolkata"));
        StringBuilder bad = new StringBuilder();
        Map<String, Object> noSlug = new HashMap<>(ok);
        noSlug.remove("slug");
        int st = http(HttpMethod.POST, "/internal/v1/ops/provisioning-jobs", operator.toString(), noSlug);
        if (st >= 500) bad.append("missing slug -> ").append(st).append("; ");
        Map<String, Object> noEmail = new HashMap<>(ok);
        noEmail.remove("ownerEmail");
        st = http(HttpMethod.POST, "/internal/v1/ops/provisioning-jobs", operator.toString(), noEmail);
        if (st >= 500) bad.append("missing owner email -> ").append(st).append("; ");
        st = http(HttpMethod.POST, "/internal/v1/ops/provisioning-jobs", UUID.randomUUID().toString(), ok);
        if (st >= 500) bad.append("unknown operator id -> ").append(st).append("; ");
        st = http(HttpMethod.POST, "/internal/v1/ops/provisioning-jobs", operator.toString(), "garbage");
        if (st >= 500) bad.append("non-object body -> ").append(st).append("; ");
        Map<String, Object> badRegion = new HashMap<>(ok);
        badRegion.put("region", "ZZ");
        st = http(HttpMethod.POST, "/internal/v1/ops/provisioning-jobs", operator.toString(), badRegion);
        if (st != 400) bad.append("unknown region -> ").append(st).append("; ");
        assertTrue(bad.length() == 0, "unexpected statuses: " + bad);
    }

    // P03
    @Test
    void badLifecycleRequestsAre4xxNotA500() {
        assertEquals(404, http(HttpMethod.POST, "/internal/v1/ops/tenants/" + UUID.randomUUID() + "/lifecycle-requests", "op-a", Map.of("to", "suspended", "reason", "x")), "unknown tenant");
        FakeCell cell = new FakeCell();
        OperatorProvisioningController c = controller(cell);
        var v = (ProvisioningSaga.JobView) c.create(BEARER, operator.toString(), job("b" + UUID.randomUUID().toString().substring(0, 8))).getBody();
        c.run(BEARER, v.jobId());
        int s = http(HttpMethod.POST, "/internal/v1/ops/tenants/" + v.tenantId() + "/lifecycle-requests", "op-a", Map.of("to", "banana", "reason", "x"));
        assertTrue(s < 500, "bogus target state answered " + s);
    }

    // P04, P05, P08
    @Test
    void lookAlikeOperatorIdsCannotSelfApprove_replayCallsTheCellOnce_thirdOperatorCannotTakeOver() {
        FakeCell cell = new FakeCell();
        OperatorProvisioningController c = controller(cell);
        var v = (ProvisioningSaga.JobView) c.create(BEARER, operator.toString(), job("s" + UUID.randomUUID().toString().substring(0, 8))).getBody();
        c.run(BEARER, v.jobId());
        cell.calls.clear();
        var asked = (Map<?, ?>) c.request(BEARER, "op-a", v.tenantId(), new OperatorProvisioningController.LifecycleMove("suspended", "non-payment")).getBody();
        UUID req = (UUID) asked.get("requestId");
        for (String lookAlike : new String[] {"op-a ", " op-a"}) {
            assertEquals(403, refusal(() -> c.approve(BEARER, lookAlike, req)), "self-approval as '" + lookAlike + "'");
            assertTrue(cell.calls.isEmpty(), "the cell was called after a look-alike self-approval '" + lookAlike + "'");
        }
        assertEquals("executed", ((Map<?, ?>) c.approve(BEARER, "op-b", req).getBody()).get("status"));
        assertEquals("executed", ((Map<?, ?>) c.approve(BEARER, "op-b", req).getBody()).get("status"), "replay");
        assertEquals("executed", ((Map<?, ?>) c.approve(BEARER, "op-c", req).getBody()).get("status"), "late third operator sees the final status");
        assertEquals(1, cell.lifecycleBodies.size(), "the cell moved once");
        assertEquals(1, cell.calls.stream().filter("lifecycle"::equals).count());
    }

    // P06
    @Test
    void runningADoneJobAgainDoesNotCallTheCellAgain() {
        FakeCell cell = new FakeCell();
        OperatorProvisioningController c = controller(cell);
        var v = (ProvisioningSaga.JobView) c.create(BEARER, operator.toString(), job("d" + UUID.randomUUID().toString().substring(0, 8))).getBody();
        assertEquals("done", ((ProvisioningSaga.JobView) c.run(BEARER, v.jobId()).getBody()).status());
        int calls = cell.calls.size();
        assertEquals("done", ((ProvisioningSaga.JobView) c.run(BEARER, v.jobId()).getBody()).status());
        assertEquals(calls, cell.calls.size());
        assertEquals(1, cell.tenants.size());
        assertNotEquals(0, calls);
    }
}

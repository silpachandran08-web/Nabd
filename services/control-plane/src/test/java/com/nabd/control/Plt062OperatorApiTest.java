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
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PLT-062 AC2/AC4: the operator REST door. The bearer is checked over HTTP; the saga behind it runs against a fake cell. */
class Plt062OperatorApiTest extends ControlPlaneTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired ObjectMapper json;
    UUID operator;

    @BeforeAll
    void operator() {
        operator = UUID.randomUUID();
        superuser().update("INSERT INTO master.operators (id, name, email, role) VALUES (?, 'Op', ?, 'super_admin')", operator, "op-" + operator + "@nabd.test");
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

    @Test
    void everyOperatorRouteRefusesACallerWithoutTheInternalBearer() {
        HttpHeaders h = new HttpHeaders();
        h.set("X-Operator-Id", operator.toString());
        for (String path : new String[] {"/internal/v1/ops/provisioning-jobs", "/internal/v1/ops/provisioning-jobs/" + UUID.randomUUID() + "/retry",
                "/internal/v1/ops/tenants/" + UUID.randomUUID() + "/lifecycle-requests", "/internal/v1/ops/lifecycle-requests/" + UUID.randomUUID() + "/approve"}) {
            assertEquals(401, rest.exchange(path, HttpMethod.POST, new HttpEntity<>(new HashMap<>(), h), String.class).getStatusCode().value(), path);
        }
        h.setBearerAuth("wrong");
        assertEquals(401, rest.exchange("/internal/v1/ops/provisioning-jobs/" + UUID.randomUUID(), HttpMethod.GET, new HttpEntity<>(h), String.class).getStatusCode().value());
    }

    @Test
    void aFailedStepShowsInTheJobAndRetryFromTheOperatorDoorFinishesIt() {
        FakeCell cell = new FakeCell();
        OperatorProvisioningController c = controller(cell);
        String slug = "o" + UUID.randomUUID().toString().substring(0, 8);
        cell.refuse.put("seed_presets", new CellException(422, "PRESETS_REFUSED", "no", false));

        ResponseEntity<?> r = c.create(BEARER, operator.toString(), job(slug));
        assertEquals(201, r.getStatusCode().value());
        var queued = (ProvisioningSaga.JobView) r.getBody();
        assertEquals("queued", queued.status());

        var failed = (ProvisioningSaga.JobView) c.run(BEARER, queued.jobId()).getBody();
        assertEquals("failed", failed.status());
        assertEquals("seed_presets", failed.failedStep());

        cell.refuse.clear();
        var done = (ProvisioningSaga.JobView) c.retry(BEARER, queued.jobId()).getBody();
        assertEquals("done", done.status());
        assertEquals(1, cell.tenants.size(), "one clinic only");
        assertEquals(401, c.retry("Bearer nope", queued.jobId()).getStatusCode().value());
        assertEquals(409, refusal(() -> c.retry(BEARER, queued.jobId())), "a done job cannot be retried");
        assertEquals(400, refusal(() -> c.create(BEARER, "not-a-uuid", job("x" + slug))));
    }

    @Test
    void suspendIsRequestedByOneOperatorAndOnlyAnotherOneMakesTheCellMove() {
        FakeCell cell = new FakeCell();
        OperatorProvisioningController c = controller(cell);
        var v = (ProvisioningSaga.JobView) c.create(BEARER, operator.toString(), job("l" + UUID.randomUUID().toString().substring(0, 8))).getBody();
        c.run(BEARER, v.jobId());
        cell.calls.clear();

        var asked = (Map<?, ?>) c.request(BEARER, "op-a", v.tenantId(), new OperatorProvisioningController.LifecycleMove("suspended", "non-payment")).getBody();
        UUID req = (UUID) asked.get("requestId");
        assertEquals(403, refusal(() -> c.approve(BEARER, "op-a", req)), "the asker cannot approve");
        assertTrue(cell.calls.isEmpty(), "nothing reaches the cell before a second operator approves");
        assertEquals("executed", ((Map<?, ?>) c.approve(BEARER, "op-b", req).getBody()).get("status"));
        assertEquals(1, cell.lifecycleBodies.size());
        assertEquals(400, c.request(BEARER, "", v.tenantId(), new OperatorProvisioningController.LifecycleMove("suspended", "x")).getStatusCode().value());
    }

    /** The status the exception handler turns a refusal into. */
    private int refusal(java.util.function.Supplier<ResponseEntity<?>> call) {
        try {
            return call.get().getStatusCode().value();
        } catch (CellException e) {
            return e.status();
        }
    }
}

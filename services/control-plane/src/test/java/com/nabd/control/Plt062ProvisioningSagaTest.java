package com.nabd.control;

import com.nabd.control.provisioning.CellClient;
import com.nabd.control.provisioning.CellClient.CellException;
import com.nabd.control.provisioning.HttpCellClient;
import com.nabd.control.provisioning.LifecycleApprovals;
import com.nabd.control.provisioning.ProvisioningSaga;
import com.nabd.control.provisioning.ProvisioningSaga.JobView;
import com.nabd.control.provisioning.ProvisioningSaga.Request;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLT-062 Control Plane side, against a fake cell that behaves like Core's command endpoint (it answers a repeated
 * Idempotency-Key from its stored result). Core's real endpoint is proved by Plt062CellProvisioningApiTest in the backend;
 * the two are not joined in one test (they are separate modules with separate databases).
 */
class Plt062ProvisioningSagaTest extends ControlPlaneTestBase {

    /** One cell: keyed results, the tenants that exist in it, and switches to refuse or to lose a response. */
    static class FakeCell implements CellClient {
        final Map<UUID, Map<String, Object>> byKey = new HashMap<>();
        final Set<UUID> tenants = new LinkedHashSet<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> lifecycleBodies = new ArrayList<>();
        final Map<String, CellException> refuse = new HashMap<>();
        String dropResponseOnceAfter;

        private Map<String, Object> once(UUID key, String label, java.util.function.Supplier<Map<String, Object>> effect) {
            calls.add(label);
            CellException refusal = refuse.get(label);
            if (refusal != null) throw refusal;
            Map<String, Object> out = byKey.get(key);
            if (out == null) {
                out = effect.get();
                byKey.put(key, out);
                if (label.equals(dropResponseOnceAfter)) { // the cell did the work, the answer never arrived
                    dropResponseOnceAfter = null;
                    throw new CellException(0, "CELL_UNREACHABLE", "connection reset", true);
                }
            }
            return out;
        }

        @Override
        public Map<String, Object> createTenant(String cell, UUID key, Map<String, Object> body) {
            return once(key, "create_tenant", () -> {
                UUID id = UUID.fromString((String) body.get("tenantId"));
                tenants.add(id);
                return Map.of("tenantId", id.toString());
            });
        }

        @Override
        public Map<String, Object> step(String cell, UUID key, UUID tenantId, String step) {
            return once(key, step, () -> Map.of("tenantId", tenantId.toString(), "step", step, "status", "done"));
        }

        @Override
        public Map<String, Object> compensate(String cell, UUID key, UUID tenantId, String step) {
            return once(key, "undo_" + step, () -> {
                if (step.equals("create_tenant")) tenants.remove(tenantId);
                return Map.of("tenantId", tenantId.toString(), "step", step, "status", "compensated");
            });
        }

        @Override
        public Map<String, Object> lifecycle(String cell, UUID key, UUID tenantId, Map<String, Object> body) {
            return once(key, "lifecycle", () -> {
                lifecycleBodies.add(body);
                return Map.of("tenantId", tenantId.toString(), "status", body.get("to"));
            });
        }
    }

    @Autowired ObjectMapper json;
    @Autowired ProvisioningSaga realSaga;
    UUID operator;

    @BeforeAll
    void operator() {
        operator = UUID.randomUUID();
        superuser().update("INSERT INTO master.operators (id, name, email, role) VALUES (?, 'Op', ?, 'super_admin')", operator, "op-" + operator + "@nabd.test");
    }

    private ProvisioningSaga saga(FakeCell cell) {
        return new ProvisioningSaga(jdbc, json, cell);
    }

    private Request clinic(String slug, String region) {
        return new Request(operator, slug, "Clinic " + slug, region, "Asha Owner", slug + "@owner.test", "+919800000001", "Asia/Kolkata", "starter",
                "Brand " + slug, "clinic", null, null, null, null);
    }

    private static String slug() {
        return "s" + UUID.randomUUID().toString().substring(0, 8);
    }

    // ---- AC1 ----

    @Test
    void aNewIndiaClinicCompletesEveryStepInTheInCellAndOnlyThere() {
        FakeCell in = new FakeCell();
        ProvisioningSaga saga = saga(in);
        UUID job = saga.submit(clinic(slug(), "IN"));
        JobView v = saga.run(job);

        assertEquals("done", v.status());
        assertEquals("in", v.cell());
        assertEquals(List.of("reserve_slug", "pin_region", "create_tenant", "seed_presets", "invite_owner", "go_live"), v.completed());
        assertEquals(List.of("create_tenant", "seed_presets", "invite_owner", "go_live"), in.calls);
        assertEquals(Set.of(v.tenantId()), in.tenants);
        assertTrue(Duration.between(v.startedAt(), v.finishedAt()).compareTo(Duration.ofMinutes(10)) < 0);
        Map<String, Object> dir = jdbc.queryForMap("SELECT region_code, cell FROM tenant_directory WHERE tenant_id = ?", v.tenantId());
        assertEquals("IN", dir.get("region_code"));
        assertEquals("in", dir.get("cell"));
        assertEquals(v.tenantId(), jdbc.queryForObject("SELECT created_tenant_id FROM master.provisioning_jobs WHERE id = ?", UUID.class, job));
    }

    @Test
    void theCellsProvisionedEventMarksTheJobConfirmed() throws IOException {
        FakeCell in = new FakeCell();
        ProvisioningSaga saga = saga(in);
        JobView v = saga.run(saga.submit(clinic(slug(), "IN")));
        assertFalse(v.cellConfirmed());
        ObjectNode data = (ObjectNode) json.readTree(Files.readString(Path.of("../../api/events/organization.tenant.provisioned.v1.schema.json"))).path("examples").get(0);
        data.put("tenantId", v.tenantId().toString()).put("version", 5);
        ObjectNode ce = json.createObjectNode().put("specversion", "1.0").put("id", "5").put("source", "core/organization")
                .put("type", "organization.tenant.provisioned.v1").put("subject", v.tenantId().toString()).put("tenantid", v.tenantId().toString()).put("region", "in");
        ce.set("data", data);
        valkey.opsForStream().add(StreamRecords.string(Map.of("ce", json.writeValueAsString(ce))).withStreamKey("ev:in:organization"));
        eventually(60_000, () -> realSaga.view(v.jobId()).cellConfirmed());
    }

    // ---- AC2 ----

    @Test
    void aFailingStepUndoesTheEarlierOnesInReverseShowsTheStepAndRetrySucceeds() {
        FakeCell in = new FakeCell();
        ProvisioningSaga saga = saga(in);
        in.refuse.put("invite_owner", new CellException(422, "OWNER_MISMATCH", "owner differs", false));
        UUID job = saga.submit(clinic(slug(), "IN"));
        JobView failed = saga.run(job);

        assertEquals("failed", failed.status());
        assertEquals("invite_owner", failed.failedStep());
        assertEquals("OWNER_MISMATCH", failed.failedCode());
        assertEquals(List.of("create_tenant", "seed_presets", "invite_owner", "undo_seed_presets", "undo_create_tenant"), in.calls);
        assertTrue(in.tenants.isEmpty(), "the compensation removed the tenant from the cell");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM master.slug_reservations WHERE job_id = ?", Integer.class, job), "the slug is free again");
        assertEquals(List.of("pin_region"), failed.completed(), "the region stays pinned");

        in.refuse.clear();
        in.calls.clear();
        JobView again = saga.retry(job);
        assertEquals("done", again.status());
        assertEquals(2, again.attempt());
        assertEquals(Set.of(again.tenantId()), in.tenants);
        assertEquals(List.of("create_tenant", "seed_presets", "invite_owner", "go_live"), in.calls);
    }

    @Test
    void anUndoThatIsRefusedStaysPendingAndTheNextRetryFinishesItFirst() {
        FakeCell in = new FakeCell();
        ProvisioningSaga saga = saga(in);
        in.refuse.put("go_live", new CellException(409, "REGION_PINNED", "no", false));
        in.refuse.put("undo_invite_owner", new CellException(503, "CELL_DOWN", "down", true));
        UUID job = saga.submit(clinic(slug(), "IN"));
        assertEquals("failed", saga.run(job).status());
        assertEquals(1, in.tenants.size(), "the tenant is still there: the undo did not get through");

        in.refuse.clear();
        assertEquals("done", saga.retry(job).status());
        assertEquals(1, in.tenants.size());
    }

    // ---- AC3 / AC6 ----

    @Test
    void aNetworkDropAfterCreateTenantIsRetriedWithTheSameKeyAndMakesNoSecondTenant() {
        FakeCell in = new FakeCell();
        ProvisioningSaga saga = saga(in);
        in.dropResponseOnceAfter = "create_tenant";
        JobView v = saga.run(saga.submit(clinic(slug(), "IN")));
        assertEquals("done", v.status());
        assertEquals(1, in.tenants.size());
        assertEquals(2, in.calls.stream().filter("create_tenant"::equals).count(), "sent twice");
        assertEquals(1, in.byKey.values().stream().filter(m -> m.containsKey("tenantId") && !m.containsKey("step")).count(), "one stored create result: both sends used one key");
    }

    @Test
    void runningADoneJobAgainChangesNothing() {
        FakeCell in = new FakeCell();
        ProvisioningSaga saga = saga(in);
        UUID job = saga.submit(clinic(slug(), "IN"));
        saga.run(job);
        int calls = in.calls.size();
        assertEquals("done", saga.run(job).status());
        assertEquals(calls, in.calls.size());
    }

    @Test
    void aSlugReservedByAnotherJobFailsTheNewOneAtTheFirstStep() {
        FakeCell in = new FakeCell();
        ProvisioningSaga saga = saga(in);
        String slug = slug();
        assertEquals("done", saga.run(saga.submit(clinic(slug, "IN"))).status());
        JobView second = saga.run(saga.submit(clinic(slug, "IN")));
        assertEquals("failed", second.status());
        assertEquals("reserve_slug", second.failedStep());
        assertEquals("SLUG_TAKEN", second.failedCode());
        assertEquals(1, in.tenants.size());
    }

    // ---- AC5 ----

    @Test
    void aPinnedRegionRejectsALaterChange() {
        FakeCell in = new FakeCell();
        ProvisioningSaga saga = saga(in);
        UUID job = saga.submit(clinic(slug(), "IN"));
        JobView v = saga.run(job);
        CellException e = assertThrows(CellException.class, () -> saga.changeRegion(job, "AE"));
        assertEquals("REGION_PINNED", e.code());
        assertEquals("IN", jdbc.queryForObject("SELECT region_code FROM tenant_directory WHERE tenant_id = ?", String.class, v.tenantId()));
        // and the database refuses it too, whoever writes: not only this service
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE tenant_directory SET cell = 'ae' WHERE tenant_id = ?", v.tenantId()));
        // re-applying the same values (a redelivered event) is fine
        assertEquals(1, jdbc.update("UPDATE tenant_directory SET region_code = 'IN', cell = 'in' WHERE tenant_id = ?", v.tenantId()));
    }

    // ---- AC7 ----

    @Test
    void aBranchJobUsesTheSameSagaWithCopyConfigAndOnlyTheBrandsRegion() {
        FakeCell ae = new FakeCell();
        ProvisioningSaga saga = saga(ae);
        JobView hq = saga.run(saga.submit(clinic(slug(), "AE")));
        assertEquals("ae", hq.cell());

        Request branch = new Request(operator, slug(), "Branch", null, "Asha Owner", "o@owner.test", "+971500000001", "Asia/Dubai", null, "Brand", "clinic",
                hq.tenantId(), "B2", "Street 2", List.of("services", "templates"));
        ae.calls.clear();
        JobView b = saga.run(saga.submit(branch));
        assertEquals("done", b.status());
        assertEquals("ae", b.cell());
        assertEquals("AE", b.region());
        assertEquals(List.of("reserve_slug", "pin_region", "create_tenant", "copy_config", "go_live"), b.completed());
        assertEquals(List.of("create_tenant", "copy_config", "go_live"), ae.calls);

        CellException e = assertThrows(CellException.class, () -> saga.submit(new Request(operator, slug(), "Branch", "IN", "A", "o@owner.test", "+9", "Asia/Dubai", null,
                "Brand", "clinic", hq.tenantId(), "B3", null, null)));
        assertEquals("REGION_PINNED", e.code());
    }

    // ---- AC4 ----

    @Test
    void suspendNeedsASecondOperatorThenTheCellIsCalledWithBothIds() {
        FakeCell in = new FakeCell();
        ProvisioningSaga saga = saga(in);
        JobView v = saga.run(saga.submit(clinic(slug(), "IN")));
        LifecycleApprovals approvals = new LifecycleApprovals(jdbc, in);
        in.calls.clear();

        UUID req = approvals.request(v.tenantId(), "suspended", "non-payment", "op-a");
        CellException self = assertThrows(CellException.class, () -> approvals.approve(req, "op-a"));
        assertEquals("SELF_APPROVAL", self.code());
        assertTrue(in.calls.isEmpty(), "no cell call before a second operator approves");

        assertEquals("executed", approvals.approve(req, "op-b"));
        assertEquals(List.of("lifecycle"), in.calls);
        assertEquals(List.of("op-a", "op-b"), in.lifecycleBodies.get(0).get("approvedBy"));
        assertEquals("executed", approvals.approve(req, "op-c"), "a finished request is not run again");
        assertEquals(1, in.lifecycleBodies.size());
    }

    @Test
    void aMoveTheCellRefusesEndsAsRejectedWithItsCode() {
        FakeCell in = new FakeCell();
        JobView v = saga(in).run(saga(in).submit(clinic(slug(), "IN")));
        LifecycleApprovals approvals = new LifecycleApprovals(jdbc, in);
        in.refuse.put("lifecycle", new CellException(409, "INVALID_TRANSITION", "no", false));
        UUID req = approvals.request(v.tenantId(), "provisioning", "x", "op-a");
        assertEquals("rejected", approvals.approve(req, "op-b"));
        assertEquals("INVALID_TRANSITION", jdbc.queryForObject("SELECT result_code FROM master.tenant_lifecycle_requests WHERE id = ?", String.class, req));
    }

    // ---- the real HTTP client, against a stub that records what the cell would receive ----

    @Test
    void httpCellClientSendsTheKeyTheTokenAndTheBodyAndMapsRefusals() throws IOException {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/tenants", ex -> {
            seen.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath() + " key=" + ex.getRequestHeaders().getFirst("Idempotency-Key")
                    + " auth=" + ex.getRequestHeaders().getFirst("Authorization") + " body=" + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            boolean refuse = ex.getRequestURI().getPath().endsWith("/lifecycle");
            byte[] out = (refuse ? "{\"type\":\"https://nabd.health/problems/INVALID_TRANSITION\"}" : "{\"tenantId\":\"x\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", refuse ? "application/problem+json" : "application/json");
            ex.sendResponseHeaders(refuse ? 409 : 201, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        try {
            ControlPlaneProperties props = new ControlPlaneProperties(List.of("in"), "c", new ControlPlaneProperties.Copy("", "", "", ""),
                    new ControlPlaneProperties.Cells(Map.of("in", "http://127.0.0.1:" + server.getAddress().getPort()), "tok"));
            HttpCellClient client = new HttpCellClient(props);
            UUID key = UUID.randomUUID(), t = UUID.randomUUID();
            assertEquals("x", client.createTenant("in", key, Map.of("slug", "a")).get("tenantId"));
            assertEquals("POST /internal/v1/tenants key=" + key + " auth=Bearer tok body={\"slug\":\"a\"}", seen.get(0));
            CellException e = assertThrows(CellException.class, () -> client.lifecycle("in", key, t, Map.of("to", "suspended")));
            assertEquals("INVALID_TRANSITION", e.code());
            assertFalse(e.retryable());
            assertEquals("CELL_NOT_CONFIGURED", assertThrows(CellException.class, () -> client.step("ae", key, t, "go_live")).code());
        } finally {
            server.stop(0);
        }
        // nothing listens any more: a dropped connection is retryable
        ControlPlaneProperties dead = new ControlPlaneProperties(List.of("in"), "c", new ControlPlaneProperties.Copy("", "", "", ""),
                new ControlPlaneProperties.Cells(Map.of("in", "http://127.0.0.1:9"), "tok"));
        CellException e = assertThrows(CellException.class, () -> new HttpCellClient(dead).step("in", UUID.randomUUID(), UUID.randomUUID(), "go_live"));
        assertTrue(e.retryable());
    }
}

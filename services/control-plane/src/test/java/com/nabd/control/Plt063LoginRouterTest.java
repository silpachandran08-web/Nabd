package com.nabd.control;

import com.nabd.control.ops.CellOpsClient;
import com.nabd.control.ops.FleetController;
import com.nabd.control.provisioning.ProvisioningSaga;
import com.nabd.control.router.LoginRouter;
import com.nabd.control.router.LoginRouterController;
import com.nabd.control.router.LoginRouterProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PLT-063: the global login router, its HMAC-only table and the federated fleet view. */
class Plt063LoginRouterTest extends ControlPlaneTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired LoginRouter router;
    @Autowired ObjectMapper json;

    private JsonNode resolve(String identifier) {
        ResponseEntity<String> r = rest.postForEntity("/v1/login-router/resolve", Map.of("identifier", identifier), String.class);
        assertEquals(200, r.getStatusCode().value());
        return json.readTree(r.getBody());
    }

    private ResponseEntity<String> register(String token, String identifier, String region) {
        HttpHeaders h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        return rest.exchange("/internal/v1/login-routes", org.springframework.http.HttpMethod.POST,
                new HttpEntity<>(Map.of("identifier", identifier, "region", region), h), String.class);
    }

    @BeforeAll
    void routes() {
        assertEquals(204, register("router-token", "Dr.Asha@Clinic.in", "IN").getStatusCode().value());
        assertEquals(204, register("router-token", "+91 98765-43210", "IN").getStatusCode().value());
    }

    // ---- AC1 ----

    @Test
    void aRegisteredEmailAndMobileResolveToTheirRegionHostWhateverTheCasingOrSpacing() {
        JsonNode email = resolve("  dr.asha@CLINIC.in ");
        assertEquals("in.test.nabd", email.path("regionHost").asString());
        assertEquals("IN", email.path("regionCode").asString());
        assertEquals("in.test.nabd", resolve("+919876543210").path("regionHost").asString());
    }

    @Test
    void resolveStaysFastOnAWarmTable() {
        for (int i = 0; i < 20; i++) resolve("dr.asha@clinic.in");
        List<Long> ms = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            long t = System.nanoTime();
            router.resolve(i % 2 == 0 ? "dr.asha@clinic.in" : "nobody" + i + "@clinic.in");
            ms.add((System.nanoTime() - t) / 1_000_000);
        }
        ms.sort(null);
        assertTrue(ms.get(94) < 50, "p95 of the lookup is under 50 ms, was " + ms.get(94));
    }

    // ---- AC2 ----

    @Test
    void anUnknownIdentifierGetsTheSameStatusShapeAndCountryListAsAKnownOne() {
        JsonNode known = resolve("dr.asha@clinic.in");
        JsonNode unknown = resolve("nobody@nowhere.example");
        Set<String> knownFields = new HashSet<>(known.propertyNames());
        Set<String> unknownFields = new HashSet<>(unknown.propertyNames());
        assertEquals(knownFields, unknownFields);
        assertEquals(known.path("regions"), unknown.path("regions"));
        assertEquals(2, unknown.path("regions").size(), "the user is offered the countries to choose from");
        assertTrue(unknown.path("regionHost").isNull());
    }

    // ---- AC3 ----

    @Test
    void theTableHoldsOnlyHmacsAndRegionCodes() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM login_routes");
        assertFalse(rows.isEmpty());
        for (Map<String, Object> row : rows) {
            assertEquals(Set.of("identifier_hmac", "region", "cell", "updated_at"), row.keySet());
            byte[] hmac = (byte[]) row.get("identifier_hmac");
            assertEquals(32, hmac.length);
            String text = new String(hmac, java.nio.charset.StandardCharsets.ISO_8859_1) + row;
            assertFalse(text.contains("asha") || text.contains("98765") || text.contains("clinic"), "no email or phone is stored");
            assertTrue(row.get("region").toString().matches("[A-Z]{2}"));
        }
    }

    @Test
    void eachRegionKeysItsOwnHmacAndTheNewerRouteWins() throws Exception {
        String who = "mover-" + UUID.randomUUID() + "@clinic.test";
        long before = jdbc.queryForObject("SELECT count(*) FROM login_routes", Long.class);
        assertEquals(204, register("router-token", who, "IN").getStatusCode().value());
        Thread.sleep(5);
        assertEquals(204, register("router-token", who, "AE").getStatusCode().value());
        assertEquals(before + 2, jdbc.queryForObject("SELECT count(*) FROM login_routes", Long.class), "one row per region: the HMACs differ");
        assertEquals("ae.test.nabd", resolve(who).path("regionHost").asString());
    }

    @Test
    void registeringNeedsTheServiceTokenAndAKnownRegion() {
        assertEquals(401, register(null, "x@y.test", "IN").getStatusCode().value());
        assertEquals(401, register("wrong", "x@y.test", "IN").getStatusCode().value());
        ResponseEntity<String> r = register("router-token", "x@y.test", "ZZ");
        assertEquals(422, r.getStatusCode().value());
        assertTrue(String.valueOf(r.getHeaders().getContentType()).contains("problem+json"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM login_routes WHERE region = 'ZZ'", Long.class));
    }

    @Test
    void aProvisionedOwnerIsRoutedOnceTheClinicIsLive() {
        UUID operator = UUID.randomUUID();
        superuser().update("INSERT INTO master.operators (id, name, email, role) VALUES (?, 'Op', ?, 'super_admin')", operator, "op-" + operator + "@nabd.test");
        var cell = new Plt062ProvisioningSagaTest.FakeCell();
        var saga = new ProvisioningSaga(jdbc, json, cell);
        saga.setLoginRouter(router);
        String slug = "r" + UUID.randomUUID().toString().substring(0, 8);
        String email = slug + "@owner.test";
        var job = saga.submit(new ProvisioningSaga.Request(operator, slug, "Clinic " + slug, "AE", "Owner", email, "+971500000123", "Asia/Dubai", "starter",
                "Brand", "clinic", null, null, null, null));
        assertEquals("done", saga.run(job).status());
        assertEquals("ae.test.nabd", resolve(email).path("regionHost").asString());
        assertEquals("ae.test.nabd", resolve("+971 50 000 0123").path("regionHost").asString());
    }

    // ---- rate limit ----

    @Test
    void resolveIsRateLimitedPerClientIp() {
        var props = new LoginRouterProperties(Map.of("IN", "p"), Map.of("IN", "in.test.nabd"), "t", 3);
        var controller = new LoginRouterController(new LoginRouter(jdbc, props), props);
        int[] codes = new int[5];
        for (int i = 0; i < 5; i++) codes[i] = call(controller, "10.0.0.1").getStatusCode().value();
        assertEquals(List.of(200, 200, 200, 429, 429), List.of(codes[0], codes[1], codes[2], codes[3], codes[4]));
        assertEquals(HttpStatus.OK, call(controller, "10.0.0.2").getStatusCode(), "another client is not affected");
    }

    // ---- AC4 / AC5 ----

    @Test
    void theFleetViewKeepsOnlyAggregatesAndShowsAnUnreachableCellAsUnavailable() throws Exception {
        CellOpsClient fake = cell -> {
            if (cell.equals("ae")) throw new IllegalStateException("connection refused");
            return Map.of("tenants", 7, "facilities", 5, "sloStatus", "OK",
                    "auditChain", Map.of("verifyRuns", 10, "verifyFailures", 0, "patientName", "Asha"),
                    "queueLag", Map.of("pending", 2, "dead", 0, "oldestPendingSeconds", 1.5),
                    "patientId", UUID.randomUUID().toString(), "patients", List.of(Map.of("mrn", "M1")));
        };
        var props = new ControlPlaneProperties(List.of("in", "ae"), "c", new ControlPlaneProperties.Copy("", "", "", ""),
                new ControlPlaneProperties.Cells(Map.of("in", "http://in", "ae", "http://ae"), "t"));
        var fleet = new FleetController(fake, props, new LoginRouterProperties(Map.of(), Map.of(), "router-token", 30));
        assertEquals(401, fleet.fleet(null).getStatusCode().value());

        String body = json.writeValueAsString(fleet.fleet("Bearer router-token").getBody());
        JsonNode regions = json.readTree(body).path("regions");
        assertEquals(2, regions.size());
        JsonNode ae = regions.get(0), in = regions.get(1);
        assertEquals("ae", ae.path("cell").asString());
        assertFalse(ae.path("available").asBoolean());
        assertTrue(in.path("available").asBoolean());
        assertEquals(7, in.path("summary").path("tenants").asInt());

        Set<String> allowed = Set.of("regions", "cell", "region", "available", "summary", "tenants", "facilities", "sloStatus", "auditChain", "queueLag",
                "verifyRuns", "verifyFailures", "pending", "dead", "oldestPendingSeconds");
        Set<String> seen = new HashSet<>();
        collect(json.readTree(body), seen);
        seen.removeAll(allowed);
        assertEquals(Set.of(), seen, "no field beyond the regional aggregates (no patient-level field)");
    }

    private static void collect(JsonNode n, Set<String> names) {
        n.propertyNames().forEach(k -> {
            names.add(k);
            collect(n.get(k), names);
        });
        n.forEach(c -> collect(c, names));
    }

    private ResponseEntity<?> call(LoginRouterController c, String ip) {
        var req = new MockHttpServletRequest();
        req.setRemoteAddr(ip);
        return c.resolve(new LoginRouterController.ResolveRequest("a@b.test"), req);
    }
}

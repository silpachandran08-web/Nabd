package com.nabd.control;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.nabd.control.ops.FleetController;
import com.nabd.control.router.LoginRouter;
import com.nabd.control.router.LoginRouterController;
import com.nabd.control.router.LoginRouterProperties;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PLT-063 QA (independent): adversarial probes of the login router and the fleet projection. @Disabled tests prove production defects. */
class Plt063QaLoginRouterTest extends ControlPlaneTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired LoginRouter router;
    @Autowired ObjectMapper json;

    private ResponseEntity<String> post(String path, Object body, String token) {
        HttpHeaders h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), String.class);
    }

    // ---- AC2: enumeration ----

    @Test
    void knownAndUnknownGetTheSameStatusAndHeaderNamesAndUnusableInputIsAlsoA200WithTheSameShape() {
        post("/internal/v1/login-routes", Map.of("identifier", "qa.known@clinic.test", "region", "IN"), "router-token");
        var known = post("/v1/login-router/resolve", Map.of("identifier", "qa.known@clinic.test"), null);
        var unknown = post("/v1/login-router/resolve", Map.of("identifier", "qa.nobody@clinic.test"), null);
        var junk = post("/v1/login-router/resolve", Map.of("identifier", "   "), null);
        assertEquals(known.getStatusCode(), unknown.getStatusCode());
        assertEquals(known.getStatusCode(), junk.getStatusCode());
        for (var r : List.of(unknown, junk)) {
            Set<String> a = new HashSet<>(known.getHeaders().headerNames()), b = new HashSet<>(r.getHeaders().headerNames());
            a.remove("Content-Length"); b.remove("Content-Length");
            assertEquals(a, b, "no header that only a known identifier carries");
            assertEquals(json.readTree(known.getBody()).propertyNames().stream().sorted().toList(),
                    json.readTree(r.getBody()).propertyNames().stream().sorted().toList());
        }
    }

    @Test
    void lookupTimeDoesNotSeparateKnownFromUnknown() {
        router.register("qa.timing@clinic.test", "IN");
        for (int i = 0; i < 200; i++) router.resolve("qa.timing@clinic.test"); // warm
        List<Long> known = new ArrayList<>(), unknown = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            long t = System.nanoTime();
            router.resolve("qa.timing@clinic.test");
            known.add(System.nanoTime() - t);
            t = System.nanoTime();
            router.resolve("qa.absent" + i + "@clinic.test");
            unknown.add(System.nanoTime() - t);
        }
        known.sort(null); unknown.sort(null);
        long diffMs = Math.abs(known.get(150) - unknown.get(150)) / 1_000_000;
        assertTrue(diffMs < 3, "median known vs unknown differs by " + diffMs + " ms");
    }

    @Test
    void xForwardedForCannotBeUsedToDodgeTheLimit() {
        var props = new LoginRouterProperties(Map.of("IN", "p"), Map.of("IN", "in.test.nabd"), "t", 2);
        var controller = new LoginRouterController(new LoginRouter(jdbc, props), props);
        int[] codes = new int[4];
        for (int i = 0; i < 4; i++) {
            var req = new MockHttpServletRequest();
            req.setRemoteAddr("10.9.9.9");
            req.addHeader("X-Forwarded-For", "203.0.113." + i);
            codes[i] = controller.resolve(new LoginRouterController.ResolveRequest("a@b.test"), req).getStatusCode().value();
        }
        assertEquals(List.of(200, 200, 429, 429), List.of(codes[0], codes[1], codes[2], codes[3]));
    }

    // ---- HMAC key handling ----

    @Test
    void storedValueIsAKeyedHmacNotAPlainHashAndNothingIsLoggedOnResolveOrRegister() throws Exception {
        String id = "qa.hmac-" + UUID.randomUUID() + "@clinic.test";
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
        try {
            assertEquals(204, post("/internal/v1/login-routes", Map.of("identifier", id, "region", "IN"), "router-token").getStatusCode().value());
            post("/v1/login-router/resolve", Map.of("identifier", id), null);
            post("/internal/v1/login-routes", Map.of("identifier", id, "region", "ZZ"), "router-token"); // rejected path
        } finally {
            root.detachAppender(logs);
        }
        for (ILoggingEvent e : logs.list) {
            String m = e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage());
            assertFalse(m.contains(id), "identifier leaked into a log line: " + e.getLoggerName());
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("pepper-in".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] keyed = mac.doFinal(id.getBytes(StandardCharsets.UTF_8));
        byte[] plain = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM login_routes WHERE identifier_hmac = ?", Long.class, keyed));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM login_routes WHERE identifier_hmac = ?", Long.class, plain), "not an unkeyed SHA-256");
    }

    @Test
    void nothingSecretIsHardCodedInMainSources() throws Exception {
        for (String f : List.of("src/main/resources/application.yml")) {
            String yml = java.nio.file.Files.readString(java.nio.file.Path.of(f));
            assertFalse(yml.matches("(?s).*peppers?\\.[A-Za-z]+:\\s*[^$\\s].*"), "no pepper value in " + f);
            assertTrue(yml.contains("internal-token: ${LOGIN_ROUTER_INTERNAL_TOKEN:}"));
        }
    }

    @Test
    void theOpenRedirectTargetComesOnlyFromConfiguredHostsNeverFromTheRequest() {
        post("/internal/v1/login-routes", Map.of("identifier", "qa.redirect@clinic.test", "region", "IN"), "router-token");
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("identifier", "qa.redirect@clinic.test");
        body.put("regionHost", "evil.example");
        body.put("host", "evil.example");
        var r = post("/v1/login-router/resolve", body, null);
        JsonNode n = json.readTree(r.getBody());
        assertEquals("in.test.nabd", n.path("regionHost").asString());
        for (JsonNode reg : n.path("regions")) assertTrue(Set.of("in.test.nabd", "ae.test.nabd").contains(reg.path("host").asString()));
        // a registration can name only a region code ([A-Z]{2}); a host-looking region is refused
        assertEquals(422, post("/internal/v1/login-routes", Map.of("identifier", "x@y.test", "region", "evil.example"), "router-token").getStatusCode().value());
    }

    // ---- defects (disabled so the branch stays green) ----

    @Test
    @Disabled("DEFECT QA-063-1 (high for AC1 if the router host differs from the sign-in host): the Control Plane has no CORS configuration and the page calls "
            + "it cross-origin with a JSON POST, so the browser preflight gets no Access-Control-Allow-Origin. Enable once CORS exists (or the call is same-origin by contract).")
    void thePreflightFromTheGlobalSignInOriginIsAnswered() throws Exception {
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(rest.getRootUri() + "/v1/login-router/resolve"))
                .method("OPTIONS", java.net.http.HttpRequest.BodyPublishers.noBody())
                .header("Origin", "https://signin.nabd.example").header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "content-type").build();
        var res = java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertNotNull(res.headers().firstValue("Access-Control-Allow-Origin").orElse(null), "status " + res.statusCode());
    }

    @Test
    @Disabled("DEFECT QA-063-2 (medium): the fleet projection copies the five top-level keys by name but not their values, so a cell can put a nested "
            + "object (e.g. patient fields) under tenants/sloStatus/verifyRuns and it is forwarded to the operator console. Constrain values to numbers and an enum.")
    void aCellCannotSmuggleNestedFieldsThroughAnAllowedKey() throws Exception {
        var props = new ControlPlaneProperties(List.of("in"), "c", new ControlPlaneProperties.Copy("", "", "", ""),
                new ControlPlaneProperties.Cells(Map.of("in", "http://in"), "t"));
        var fleet = new FleetController(cell -> Map.of("tenants", Map.of("patientName", "Asha"), "facilities", 1, "sloStatus", Map.of("mrn", "M1"),
                "auditChain", Map.of("verifyRuns", List.of("x"), "verifyFailures", 0), "queueLag", Map.of("pending", 1, "dead", 0, "oldestPendingSeconds", 0)),
                props, new LoginRouterProperties(Map.of(), Map.of(), "router-token", 30));
        String body = json.writeValueAsString(fleet.fleet("Bearer router-token").getBody());
        assertFalse(body.contains("patientName") || body.contains("mrn"), body);
    }

    @Test
    @Disabled("DEFECT QA-063-3 (low): a cell that answers 200 with an empty or foreign JSON object is shown as available with all-null aggregates "
            + "instead of unavailable. The projection should require the five keys.")
    void aCellAnsweringWithoutTheSummaryIsUnavailable() throws Exception {
        var props = new ControlPlaneProperties(List.of("in"), "c", new ControlPlaneProperties.Copy("", "", "", ""),
                new ControlPlaneProperties.Cells(Map.of("in", "http://in"), "t"));
        var fleet = new FleetController(cell -> Map.of("hello", "world"), props, new LoginRouterProperties(Map.of(), Map.of(), "router-token", 30));
        JsonNode in = json.readTree(json.writeValueAsString(fleet.fleet("Bearer router-token").getBody())).path("regions").get(0);
        assertFalse(in.path("available").asBoolean());
    }

    @Test
    @Disabled("DEFECT QA-063-4 (low): a blank pepper (env var present but empty) makes every resolve throw IllegalArgumentException (HTTP 500) and "
            + "there is no start-up validation of peppers/hosts. Fail at boot or skip a region without a pepper.")
    void aBlankPepperDoesNotBreakResolve() {
        var props = new LoginRouterProperties(Map.of("IN", ""), Map.of("IN", "in.test.nabd"), "t", 30);
        var r = new LoginRouter(jdbc, props).resolve("a@b.test");
        assertNotNull(r);
    }
}

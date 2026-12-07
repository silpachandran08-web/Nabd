package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W17 QA-B ACC-048/050 Edge: two households, ownership, anti-enumeration, streams, log hygiene, CORS on the real app. Synthetic data only. */
@ExtendWith(OutputCaptureExtension.class)
class S17QaAcc048EdgeTest extends EdgeTestBase {

    @Autowired TestRestTemplate rest;
    @LocalServerPort int port;
    final UUID tenant = UUID.randomUUID(), tenantB = UUID.randomUUID(), doc = UUID.randomUUID(), apptA = UUID.randomUUID(), apptB = UUID.randomUUID();
    static final String PHONE_A = "+919876543210", PHONE_B = "+919811112222";
    final String hashA = Acc047BrandedSiteTest.sha("919876543210"), hashB = Acc047BrandedSiteTest.sha("919811112222");

    @BeforeEach
    void setUp() {
        valkey.keys("edge:rl:*").forEach(valkey::delete);
        UP.sites.put("clinic-a", Acc047BrandedSiteTest.site(tenant, "Clinic A", List.of(), doc, "Dr A"));
        UP.sites.put("clinic-b", Acc047BrandedSiteTest.site(tenantB, "Clinic B", List.of(), doc, "Dr B"));
        UP.profiles.put(tenant.toString(), "{\"clinicName\":\"Clinic A\",\"timeZone\":\"Asia/Kolkata\",\"doctors\":[{\"doctorId\":\"" + doc + "\",\"name\":\"Dr A\"}]}");
        UP.households.put(hashA, List.of(FakeUpstreams.member("ref-a", "Asha", 30, "self")));
        UP.households.put(hashB, List.of(FakeUpstreams.member("ref-b", "Bela", 41, "self")));
        UP.coreLog.clear();
        UP.coreHook = (line, body) -> {
            if (line.startsWith("GET /my-appointments/" + hashA)) return new String[]{"200", item(apptA, "ref-a", "Asha")};
            if (line.startsWith("GET /my-appointments/" + hashB)) return new String[]{"200", item(apptB, "ref-b", "Bela")};
            if (line.startsWith("GET /appointments/" + apptA + "?patientRef=ref-a") || line.startsWith("GET /appointments/" + apptB + "?patientRef=ref-b")) {
                return new String[]{"200", "{\"doctorId\":\"" + doc + "\",\"startTime\":\"2030-01-01T10:00:00Z\",\"status\":\"scheduled\",\"zone\":\"UTC\",\"windowHours\":4}"};
            }
            if (line.startsWith("GET /appointments/")) return new String[]{"404", "{}"};
            if (line.startsWith("POST /appointments/")) return new String[]{"200", "{\"appointmentId\":\"" + apptA + "\"}"};
            if (line.startsWith("GET /status/" + hashA)) return new String[]{"200", status(apptA, "ref-a")};
            if (line.startsWith("GET /status/" + hashB)) return new String[]{"200", status(apptB, "ref-b")};
            return null;
        };
    }

    static String item(UUID id, String ref, String name) {
        return "{\"items\":[{\"appointmentId\":\"" + id + "\",\"patientRef\":\"" + ref + "\",\"firstName\":\"" + name + "\",\"doctorId\":\"" + UUID.nameUUIDFromBytes("d".getBytes())
                + "\",\"startTime\":\"2030-01-01T10:00:00Z\",\"status\":\"scheduled\"}],\"nextCursor\":null}";
    }

    static String status(UUID id, String ref) {
        return "{\"items\":[{\"appointmentId\":\"" + id + "\",\"patientRef\":\"" + ref + "\",\"status\":\"arrived\",\"mode\":\"position\",\"text\":\"You are 2nd in line\",\"leaveHomeAlert\":true,\"p50\":null,\"position\":2}]}";
    }

    ResponseEntity<String> call(HttpMethod m, String path, String json, String session, String key) {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (session != null) h.set("Authorization", "Bearer " + session);
        if (key != null) h.set("Idempotency-Key", key);
        return rest.exchange(path, m, new HttpEntity<>(json, h), String.class);
    }

    String[] otp(String phone, String slug) {
        var r = call(HttpMethod.POST, "/public/v1/auth/otp/request", "{\"phone\":\"" + phone + "\",\"siteSlug\":\"" + slug + "\"}", null, null);
        Matcher c = Pattern.compile("\"challengeId\":\"([0-9a-f-]{36})\"").matcher(r.getBody());
        assertTrue(c.find(), r.getBody());
        Matcher code = Pattern.compile("code is (\\d{6})").matcher(UP.sms.get(UP.sms.size() - 1));
        assertTrue(code.find());
        return new String[]{c.group(1), code.group(1)};
    }

    String session(String phone, String slug) {
        String[] o = otp(phone, slug);
        var v = call(HttpMethod.POST, "/public/v1/auth/otp/verify", "{\"siteSlug\":\"" + slug + "\",\"challengeId\":\"" + o[0] + "\",\"code\":\"" + o[1] + "\"}", null, null);
        Matcher s = Pattern.compile("\"session\":\"([^\"]+)\"").matcher(v.getBody());
        assertTrue(s.find(), v.getBody());
        return s.group(1);
    }

    String sessA() { return session(PHONE_A, "clinic-a"); }
    String sessB() { return session(PHONE_B, "clinic-a"); }

    // A1, A2, A12
    @Test
    void everyRouteNeedsAValidSessionOfTheRightClinic() {
        String good = sessA();
        String[] p = good.split("\\.");
        List<String> bad = new ArrayList<>(java.util.Arrays.asList(null, "", "x", "a.b", p[0] + "." + p[1], p[0] + "." + p[1] + ".tampered", tenantB + "." + p[1] + "." + p[2],
                UUID.randomUUID() + "." + p[1] + "." + p[2], p[0] + "." + UUID.randomUUID() + "." + p[2], p[0] + "." + p[1] + "." + p[2] + ".extra"));
        for (String s : bad) {
            valkey.keys("edge:rl:*").forEach(valkey::delete); // the IP limit (30/min in tests) is not what is under test
            for (String path : List.of("/public/v1/me/appointments", "/public/v1/me/reason-codes", "/public/v1/me/queue/stream")) {
                var r = call(HttpMethod.GET, path, null, s, null);
                assertEquals(401, r.getStatusCode().value(), path + " with bad#" + bad.indexOf(s) + " " + s + " good=" + good);
                assertEquals("no-store", r.getHeaders().getCacheControl());
            }
            assertEquals(401, call(HttpMethod.POST, "/public/v1/me/appointments/" + apptA + "/cancel", "{\"reasonCode\":\"illness\"}", s, "k").getStatusCode().value());
        }
        // the session token only counts in the Authorization header, never in a URL
        assertEquals(401, call(HttpMethod.GET, "/public/v1/me/appointments?access_token=" + good + "&session=" + good, null, null, null).getStatusCode().value());
        // a Basic scheme is not a bearer
        var h = new HttpHeaders();
        h.set("Authorization", "Basic " + good);
        assertEquals(401, rest.exchange("/public/v1/me/appointments", HttpMethod.GET, new HttpEntity<>(h), String.class).getStatusCode().value());
        assertEquals(200, call(HttpMethod.GET, "/public/v1/me/appointments", null, good, null).getStatusCode().value());
    }

    // A3, A4, A5, A6
    @Test
    void anotherHouseholdsAppointmentIsIndistinguishableFromAMissingOne() {
        String b = sessB();
        for (String action : List.of("cancel", "reschedule")) {
            String body = action.equals("cancel") ? "{\"reasonCode\":\"illness\"}" : "{\"newStartTime\":\"2030-01-02T10:00:00Z\"}";
            var foreign = call(HttpMethod.POST, "/public/v1/me/appointments/" + apptA + "/" + action, body, b, "k-" + action);
            var missing = call(HttpMethod.POST, "/public/v1/me/appointments/" + UUID.randomUUID() + "/" + action, body, b, "k-" + action);
            var junk = call(HttpMethod.POST, "/public/v1/me/appointments/%20/" + action, body, b, "k-" + action);
            assertEquals(404, foreign.getStatusCode().value(), action);
            assertEquals(missing.getBody(), foreign.getBody(), action);
            assertEquals(junk.getBody(), foreign.getBody(), action);
            assertFalse(foreign.getBody().contains(apptA.toString()), "id not echoed");
            // a bad body must not turn a foreign id into a 400 (that would confirm it exists)
            var foreignBad = call(HttpMethod.POST, "/public/v1/me/appointments/" + apptA + "/" + action, "{}", b, "k-bad-" + action);
            var missingBad = call(HttpMethod.POST, "/public/v1/me/appointments/" + UUID.randomUUID() + "/" + action, "{}", b, "k-bad-" + action);
            assertEquals(404, foreignBad.getStatusCode().value(), action + " bad body");
            assertEquals(missingBad.getBody(), foreignBad.getBody());
            // no key: same answer for foreign and missing
            var nk1 = call(HttpMethod.POST, "/public/v1/me/appointments/" + apptA + "/" + action, body, b, null);
            var nk2 = call(HttpMethod.POST, "/public/v1/me/appointments/" + UUID.randomUUID() + "/" + action, body, b, null);
            assertEquals(nk1.getStatusCode(), nk2.getStatusCode());
            assertEquals(nk1.getBody(), nk2.getBody());
        }
        assertFalse(UP.coreLog.stream().anyMatch(l -> l.startsWith("POST /appointments/" + apptA)), "Core never asked to act on a foreign appointment");
        // B's list: own hash only, query-string tricks ignored
        var list = call(HttpMethod.GET, "/public/v1/me/appointments?phone=" + PHONE_A + "&patientRef=ref-a&phoneHash=" + hashA, null, b, null);
        assertEquals(200, list.getStatusCode().value());
        assertTrue(list.getBody().contains(apptB.toString()));
        assertFalse(list.getBody().contains(apptA.toString()) || list.getBody().contains("Asha"), list.getBody());
        assertFalse(UP.coreLog.stream().anyMatch(l -> l.contains("/my-appointments/" + hashA)), "A's hash never requested with B's session");
        // and B can act on its own
        assertEquals(200, call(HttpMethod.POST, "/public/v1/me/appointments/" + apptB + "/cancel", "{\"reasonCode\":\"illness\"}", b, "kb").getStatusCode().value());
    }

    // A7
    @Test
    void streamIsOwnEntriesOnly_andCappedAtThreePerPhone() throws Exception {
        String b = sessB();
        var client = HttpClient.newHttpClient();
        List<InputStream> open = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                var res = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/public/v1/me/queue/stream?phoneHash=" + hashA)).header("Authorization", "Bearer " + b).build(), HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200, res.statusCode());
                open.add(res.body());
                String first = new String(res.body().readNBytes(400));
                assertFalse(first.contains(apptA.toString()) || first.contains("Asha"), first);
                assertTrue(first.contains(apptB.toString()), first);
            }
            var fourth = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/public/v1/me/queue/stream")).header("Authorization", "Bearer " + b).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(429, fourth.statusCode());
            assertFalse(UP.coreLog.stream().anyMatch(l -> l.contains("/status/" + hashA)));
        } finally {
            for (InputStream s : open) s.close();
        }
    }

    // A8, A9, A13
    @Test
    void replayAndReuse() {
        String[] o = otp(PHONE_A, "clinic-a");
        var first = call(HttpMethod.POST, "/public/v1/auth/otp/verify", "{\"siteSlug\":\"clinic-a\",\"challengeId\":\"" + o[0] + "\",\"code\":\"" + o[1] + "\"}", null, null);
        assertEquals(200, first.getStatusCode().value());
        var again = call(HttpMethod.POST, "/public/v1/auth/otp/verify", "{\"siteSlug\":\"clinic-a\",\"challengeId\":\"" + o[0] + "\",\"code\":\"" + o[1] + "\"}", null, null);
        assertNotEquals(200, again.getStatusCode().value(), "an OTP code must not be reusable: " + again.getBody());
        // the other clinic's verify with this challenge must not mint a session either
        var cross = call(HttpMethod.POST, "/public/v1/auth/otp/verify", "{\"siteSlug\":\"clinic-b\",\"challengeId\":\"" + o[0] + "\",\"code\":\"" + o[1] + "\"}", null, null);
        assertNotEquals(200, cross.getStatusCode().value());
        String s = sessA();
        var c1 = call(HttpMethod.POST, "/public/v1/me/appointments/" + apptA + "/cancel", "{\"reasonCode\":\"illness\"}", s, "same-key");
        var c2 = call(HttpMethod.POST, "/public/v1/me/appointments/" + apptA + "/cancel", "{\"reasonCode\":\"illness\"}", s, "same-key");
        assertEquals(c1.getStatusCode(), c2.getStatusCode());
        assertEquals(c1.getBody(), c2.getBody());
        assertEquals(400, call(HttpMethod.POST, "/public/v1/me/appointments/" + apptA + "/cancel", "{\"reasonCode\":\"illness\"}", s, "k".repeat(65)).getStatusCode().value());
        assertEquals(400, call(HttpMethod.POST, "/public/v1/me/appointments/" + apptA + "/reschedule", "{\"newStartTime\":\"\"}", s, "k9").getStatusCode().value());
        assertEquals(400, call(HttpMethod.POST, "/public/v1/me/appointments/" + apptA + "/reschedule", null, s, "k10").getStatusCode().value());
    }

    // A10, A11
    @Test
    void upstreamOutageIsAGeneric503_andNoPhoneNameOrSecretReachesTheLogs(CapturedOutput out) {
        String s = sessA();
        String[] parts = s.split("\\.");
        call(HttpMethod.GET, "/public/v1/me/appointments", null, s, null);
        call(HttpMethod.POST, "/public/v1/me/appointments/" + apptA + "/cancel", "{\"reasonCode\":\"illness\"}", s, "kk");
        call(HttpMethod.POST, "/public/v1/me/appointments/" + apptB + "/cancel", "{\"reasonCode\":\"illness\"}", s, "kk2");
        var inner = UP.coreHook;
        UP.coreHook = (line, body) -> line.startsWith("GET /my-appointments/") ? new String[]{"500", "{\"trace\":\"boom Asha 919876543210\"}"} : inner.apply(line, body);
        var down = call(HttpMethod.GET, "/public/v1/me/appointments", null, s, null);
        assertEquals(503, down.getStatusCode().value());
        assertFalse(down.getBody().contains("boom") || down.getBody().contains("Exception") || down.getBody().contains("919876543210"), down.getBody());
        String log = out.getAll();
        for (String secret : List.of("919876543210", "9876543210", "Asha", "Bela", parts[2], hashA, "ref-a")) {
            assertFalse(log.contains(secret), "log leaks " + secret);
        }
    }

    // B4: the real app, no origins configured
    @Test
    void realAppGivesNoCorsHeadersWhenNoOriginIsConfigured() throws Exception {
        var client = HttpClient.newHttpClient();
        for (String origin : List.of("https://patient.example.test", "null", "*")) {
            var res = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/public/v1/me/appointments")).header("Origin", origin).build(), HttpResponse.BodyHandlers.ofString());
            assertNull(res.headers().firstValue("Access-Control-Allow-Origin").orElse(null), origin);
            var pre = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/public/v1/me/appointments")).header("Origin", origin)
                    .header("Access-Control-Request-Method", "GET").method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertNull(pre.headers().firstValue("Access-Control-Allow-Origin").orElse(null), "preflight " + origin);
        }
    }
}

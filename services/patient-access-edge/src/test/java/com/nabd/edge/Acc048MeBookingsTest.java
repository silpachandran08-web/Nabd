package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ACC-048: my bookings, reschedule/cancel and the own-entry queue stream on the patient web app. Synthetic data only. */
class Acc048MeBookingsTest extends EdgeTestBase {

    @Autowired TestRestTemplate rest;
    @LocalServerPort int port;
    final UUID tenant = UUID.randomUUID(), doc = UUID.randomUUID(), mine = UUID.randomUUID(), theirs = UUID.randomUUID();
    static final String PHONE = "+919876543210";
    final String hash = Acc047BrandedSiteTest.sha("919876543210");

    @BeforeEach
    void setUp() {
        valkey.keys("edge:rl:*").forEach(valkey::delete);
        UP.sites.put("clinic-a", Acc047BrandedSiteTest.site(tenant, "Clinic A", List.of(), doc, "Dr A"));
        UP.profiles.put(tenant.toString(), "{\"clinicName\":\"Clinic A\",\"timeZone\":\"Asia/Kolkata\",\"doctors\":[{\"doctorId\":\"" + doc + "\",\"name\":\"Dr A\"}]}");
        UP.households.put(hash, List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self"), FakeUpstreams.member("ref-2", "Kid", 4, "dependent")));
        UP.coreLog.clear();
        UP.coreHook = (line, body) -> {
            if (line.startsWith("GET /my-appointments/" + hash)) {
                return new String[]{"200", "{\"items\":[{\"appointmentId\":\"" + mine + "\",\"patientRef\":\"ref-2\",\"firstName\":\"Kid\",\"doctorId\":\"" + doc
                        + "\",\"startTime\":\"2030-01-01T10:00:00Z\",\"status\":\"scheduled\"}],\"nextCursor\":null}"};
            }
            if (line.startsWith("GET /appointments/" + mine + "?patientRef=ref-2")) {
                return new String[]{"200", "{\"doctorId\":\"" + doc + "\",\"startTime\":\"2030-01-01T10:00:00Z\",\"status\":\"scheduled\",\"zone\":\"UTC\",\"windowHours\":4}"};
            }
            if (line.startsWith("GET /appointments/")) return new String[]{"404", "{}"}; // not in the household
            if (line.startsWith("POST /appointments/" + mine + "/cancel")) {
                return body.contains("inside") ? new String[]{"422", "{\"windowHours\":4}"} : new String[]{"200", "{\"appointmentId\":\"" + mine + "\"}"};
            }
            if (line.startsWith("POST /appointments/" + mine + "/reschedule")) return new String[]{"409", "{}"};
            if (line.startsWith("GET /status/" + hash)) {
                return new String[]{"200", "{\"items\":[{\"appointmentId\":\"" + mine + "\",\"patientRef\":\"ref-2\",\"status\":\"arrived\",\"mode\":\"position\","
                        + "\"text\":\"You are 2nd in line\",\"leaveHomeAlert\":true,\"p50\":null,\"position\":2}]}"};
            }
            return null;
        };
    }

    ResponseEntity<String> call(HttpMethod m, String path, String json, String session, String key) {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (session != null) h.set("Authorization", "Bearer " + session);
        if (key != null) h.set("Idempotency-Key", key);
        return rest.exchange(path, m, new HttpEntity<>(json, h), String.class);
    }

    String session() {
        var r = call(HttpMethod.POST, "/public/v1/auth/otp/request", "{\"phone\":\"" + PHONE + "\",\"siteSlug\":\"clinic-a\"}", null, null);
        Matcher c = Pattern.compile("\"challengeId\":\"([0-9a-f-]{36})\"").matcher(r.getBody());
        assertTrue(c.find());
        Matcher code = Pattern.compile("code is (\\d{6})").matcher(UP.sms.get(UP.sms.size() - 1));
        assertTrue(code.find());
        var v = call(HttpMethod.POST, "/public/v1/auth/otp/verify", "{\"siteSlug\":\"clinic-a\",\"challengeId\":\"" + c.group(1) + "\",\"code\":\"" + code.group(1) + "\"}", null, null);
        Matcher s = Pattern.compile("\"session\":\"([^\"]+)\"").matcher(v.getBody());
        assertTrue(s.find());
        return s.group(1);
    }

    @Test
    void listsTheHouseholdsBookingsWithDoctorNameAndNeedsASession() {
        assertEquals(401, call(HttpMethod.GET, "/public/v1/me/appointments", null, null, null).getStatusCode().value());
        assertEquals(401, call(HttpMethod.GET, "/public/v1/me/appointments", null, tenant + "." + UUID.randomUUID() + ".x", null).getStatusCode().value());
        var r = call(HttpMethod.GET, "/public/v1/me/appointments?scope=upcoming", null, session(), null);
        assertEquals(200, r.getStatusCode().value(), r.getBody());
        assertEquals("no-store", r.getHeaders().getCacheControl());
        assertTrue(r.getBody().contains("Kid") && r.getBody().contains("Dr A") && r.getBody().contains(mine.toString()), r.getBody());
        assertEquals(400, call(HttpMethod.GET, "/public/v1/me/appointments?scope=all", null, session(), null).getStatusCode().value());
    }

    @Test
    void anotherPatientsAppointmentIsTheSame404AsAMissingOne_andCoreIsNeverAskedToActOnIt() {
        String s = session();
        var other = call(HttpMethod.POST, "/public/v1/me/appointments/" + theirs + "/cancel", "{\"reasonCode\":\"illness\"}", s, "k1");
        var missing = call(HttpMethod.POST, "/public/v1/me/appointments/not-an-id/cancel", "{\"reasonCode\":\"illness\"}", s, "k1");
        assertEquals(404, other.getStatusCode().value());
        assertEquals(404, missing.getStatusCode().value());
        assertEquals(other.getBody(), missing.getBody());
        assertFalse(UP.coreLog.stream().anyMatch(l -> l.startsWith("POST /appointments/" + theirs)), "no act call for a foreign appointment");
    }

    @Test
    void cancelAndRescheduleFollowTheSameRulesAsChat() {
        String s = session();
        assertEquals(400, call(HttpMethod.POST, "/public/v1/me/appointments/" + mine + "/cancel", "{\"reasonCode\":\"illness\"}", s, null).getStatusCode().value(), "key required");
        assertEquals(400, call(HttpMethod.POST, "/public/v1/me/appointments/" + mine + "/cancel", "{\"reasonCode\":\"made-up\"}", s, "k2").getStatusCode().value(), "only the coded list");
        var ok = call(HttpMethod.POST, "/public/v1/me/appointments/" + mine + "/cancel", "{\"reasonCode\":\"illness\"}", s, "k3");
        assertEquals(200, ok.getStatusCode().value(), ok.getBody());
        assertTrue(ok.getBody().contains("CANCELLED"));
        assertTrue(UP.coreLog.stream().anyMatch(l -> l.startsWith("POST /appointments/" + mine + "/cancel") && l.contains("ref-2") && l.contains("illness")));
        var slot = call(HttpMethod.POST, "/public/v1/me/appointments/" + mine + "/reschedule", "{\"newStartTime\":\"2030-01-02T10:00:00Z\"}", s, "k4");
        assertEquals(409, slot.getStatusCode().value());
        assertTrue(slot.getBody().contains("SLOT_TAKEN"));
        assertEquals(400, call(HttpMethod.POST, "/public/v1/me/appointments/" + mine + "/reschedule", "{\"newStartTime\":\"soon\"}", s, "k5").getStatusCode().value());
        assertEquals(404, call(HttpMethod.POST, "/public/v1/me/appointments/" + mine + "/delete", "{}", s, "k6").getStatusCode().value());
    }

    @Test
    void insideTheCancellationWindowIs422() {
        String s = session();
        var inner = UP.coreHook;
        UP.coreHook = (line, body) -> line.startsWith("POST /appointments/" + mine + "/cancel") ? new String[]{"422", "{\"windowHours\":4}"} : inner.apply(line, body);
        var r = call(HttpMethod.POST, "/public/v1/me/appointments/" + mine + "/cancel", "{\"reasonCode\":\"illness\"}", s, "k7");
        assertEquals(422, r.getStatusCode().value());
        assertTrue(r.getBody().contains("INSIDE_CANCELLATION_WINDOW") && r.getBody().contains("4"));
    }

    @Test
    void queueStreamSendsOnlyTheSessionsOwnEntriesAndNeedsASession() throws Exception {
        assertEquals(401, call(HttpMethod.GET, "/public/v1/me/queue/stream", null, null, null).getStatusCode().value());
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/public/v1/me/queue/stream")).header("Authorization", "Bearer " + session()).build();
        var res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofLines());
        assertEquals(200, res.statusCode());
        String data = res.body().filter(l -> l.startsWith("data:")).findFirst().orElseThrow();
        assertTrue(data.contains(mine.toString()) && data.contains("\"position\":2") && data.contains("2nd in line") && data.contains("\"v\":1"), data);
        assertTrue(UP.coreLog.stream().anyMatch(l -> l.contains("/status/" + hash)), "read for the session's own phone only");
    }
}

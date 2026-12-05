package com.nabd.control;

import com.nabd.control.onboarding.BusinessCalendar;
import com.nabd.control.onboarding.OnboardingCases;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** COM-018: WhatsApp onboarding cases, the region working-day SLA, sender events, the amber job and per-region time-to-active. */
class Com018OnboardingTest extends ControlPlaneTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired OnboardingCases cases;

    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() { };

    private HttpHeaders auth() {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth("router-token");
        return h;
    }

    private UUID clinic(String region) {
        UUID t = UUID.randomUUID();
        jdbc.update("INSERT INTO tenant_directory (tenant_id, region_code, cell) VALUES (?, ?, ?)", t, region, region);
        return t;
    }

    private Map<String, Object> create(UUID t) {
        ResponseEntity<Map<String, Object>> r = rest.exchange("/internal/v1/ops/whatsapp-onboarding", HttpMethod.POST, new HttpEntity<>(Map.of("tenantId", t), auth()), MAP);
        assertEquals(201, r.getStatusCode().value());
        return r.getBody();
    }

    @Test
    void slaIsTenBusinessDaysOnTheRegionCalendar() {
        LocalDate thu = LocalDate.of(2026, 12, 6); // a Sunday
        assertEquals(LocalDate.of(2026, 12, 18), BusinessCalendar.addBusinessDays("in", thu, 10)); // Sat-Sun off
        assertEquals(LocalDate.of(2026, 12, 20), BusinessCalendar.addBusinessDays("sa", thu, 10)); // Fri-Sat off: Sun-Thu working
        assertEquals(5, BusinessCalendar.businessDaysBetween("in", thu, LocalDate.of(2026, 12, 11)));
        assertEquals(0, BusinessCalendar.businessDaysBetween("in", thu, thu));
    }

    @Test
    void aNewCaseGetsTheSlaDate_stepsMoveForwardOneAtATime_andTheRouteNeedsTheBearer() {
        UUID t = clinic("in");
        Map<String, Object> c = create(t);
        assertEquals("docs", c.get("step"));
        assertEquals(BusinessCalendar.addBusinessDays("in", java.time.LocalDate.now(java.time.ZoneOffset.UTC), 10).toString(), c.get("slaDueOn"));
        assertEquals(c.get("caseId"), create(t).get("caseId")); // creating again returns the same case
        String url = "/internal/v1/ops/whatsapp-onboarding/" + c.get("caseId");
        assertEquals(409, rest.exchange(url, HttpMethod.PATCH, new HttpEntity<>(Map.of("step", "display_name"), auth()), String.class).getStatusCode().value());
        ResponseEntity<Map<String, Object>> ok = rest.exchange(url, HttpMethod.PATCH, new HttpEntity<>(Map.of("step", "business_verified", "note", "call booked"), auth()), MAP);
        assertEquals(200, ok.getStatusCode().value());
        assertEquals("business_verified", ok.getBody().get("step"));
        assertEquals("call booked", ok.getBody().get("notes"));
        ResponseEntity<Map<String, Object>> noteOnly = rest.exchange(url, HttpMethod.PATCH, new HttpEntity<>(Map.of("note", "again"), auth()), MAP);
        assertEquals("business_verified", noteOnly.getBody().get("step")); // PATCH leaves unsent fields alone
        assertEquals(401, rest.exchange(url, HttpMethod.PATCH, new HttpEntity<>(Map.of("note", "x")), String.class).getStatusCode().value());
        assertEquals(401, rest.exchange("/internal/v1/ops/whatsapp-onboarding", HttpMethod.GET, null, String.class).getStatusCode().value());
        assertEquals(404, rest.exchange("/internal/v1/ops/whatsapp-onboarding", HttpMethod.POST, new HttpEntity<>(Map.of("tenantId", UUID.randomUUID()), auth()), String.class).getStatusCode().value());
    }

    @Test
    void aSenderActivatedEventCompletesTheCase_andAReplayChangesNothing() {
        UUID t = clinic("in");
        create(t);
        String ce = "{\"specversion\":\"1.0\",\"id\":\"sender-activated:" + t + "\",\"type\":\"comms.sender.activated.v1\",\"tenantid\":\"" + t
                + "\",\"data\":{\"tenantId\":\"" + t + "\",\"senderAccountId\":\"" + UUID.randomUUID() + "\",\"at\":\"2026-12-04T10:00:00Z\",\"version\":1}}";
        valkey.opsForStream().add(StreamRecords.string(Map.of("ce", ce)).withStreamKey("ev:in:comms"));
        valkey.opsForStream().add(StreamRecords.string(Map.of("ce", ce)).withStreamKey("ev:in:comms"));
        eventually(10_000, () -> "active".equals(jdbc.queryForObject("SELECT step FROM whatsapp_onboarding_cases WHERE tenant_id = ?", String.class, t)));
        Object first = jdbc.queryForObject("SELECT activated_at FROM whatsapp_onboarding_cases WHERE tenant_id = ?", Object.class, t);
        assertNotNull(first);
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM whatsapp_onboarding_cases WHERE tenant_id = ?", Long.class, t));
    }

    @Test
    void theDailyJobFlagsACaseAtEightBusinessDaysOnce_andAnActiveCaseIsNeverFlagged() {
        UUID late = clinic("in"), fresh = clinic("in"), done = clinic("in");
        create(late);
        create(fresh);
        create(done);
        jdbc.update("UPDATE whatsapp_onboarding_cases SET started_at = now() - interval '14 days' WHERE tenant_id IN (?, ?)", late, done);
        jdbc.update("UPDATE whatsapp_onboarding_cases SET step = 'active', activated_at = now() WHERE tenant_id = ?", done);
        cases.flagAmber(LocalDate.now(java.time.ZoneOffset.UTC));
        assertNotNull(jdbc.queryForObject("SELECT amber_flagged_at FROM whatsapp_onboarding_cases WHERE tenant_id = ?", Object.class, late));
        assertEquals(0, cases.flagAmber(LocalDate.now(java.time.ZoneOffset.UTC))); // a second run flags nobody again
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM whatsapp_onboarding_cases WHERE amber_flagged_at IS NULL AND tenant_id = ?", Long.class, fresh));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM whatsapp_onboarding_cases WHERE amber_flagged_at IS NULL AND tenant_id = ?", Long.class, done));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) rest.exchange("/internal/v1/ops/whatsapp-onboarding?status=docs&region=IN", HttpMethod.GET,
                new HttpEntity<>(auth()), MAP).getBody().get("items");
        assertTrue(items.stream().anyMatch(i -> i.get("tenantId").toString().equals(late.toString()) && Boolean.TRUE.equals(i.get("amber"))));
        assertFalse(items.stream().anyMatch(i -> i.get("tenantId").toString().equals(done.toString())));
    }

    @Test
    void medianAndP90TimeToActivateArePerRegion() {
        UUID a = clinic("sa"), b = clinic("sa"), c = clinic("sa");
        for (UUID t : List.of(a, b, c)) create(t);
        // Sun 2026-11-01 start; activated after 1, 2 and 6 working days (Sun-Thu working in sa)
        String[] ends = {"2026-11-02", "2026-11-03", "2026-11-09"};
        List<UUID> ts = List.of(a, b, c);
        for (int i = 0; i < 3; i++) {
            jdbc.update("UPDATE whatsapp_onboarding_cases SET started_at = '2026-11-01T08:00:00Z', step = 'active', activated_at = ?::timestamptz WHERE tenant_id = ?",
                    ends[i] + "T08:00:00Z", ts.get(i));
        }
        Map<String, Object> body = rest.exchange("/internal/v1/ops/whatsapp-onboarding?region=sa", HttpMethod.GET, new HttpEntity<>(auth()), MAP).getBody();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> stats = (List<Map<String, Object>>) body.get("stats");
        assertEquals(1, stats.size());
        assertEquals("SA", stats.get(0).get("region"));
        assertEquals(2, stats.get(0).get("medianBusinessDays"));
        assertEquals(6, stats.get(0).get("p90BusinessDays"));
    }
}

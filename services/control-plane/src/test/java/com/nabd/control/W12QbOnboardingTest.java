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

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wave 12 QA-B on COM-018: weekend calendars, bearer variants, bad input, step order, amber boundary, event for an unknown clinic, paging. */
class W12QbOnboardingTest extends ControlPlaneTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired OnboardingCases cases;

    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() { };
    private static final String BASE = "/internal/v1/ops/whatsapp-onboarding";

    private HttpHeaders bearer(String v) {
        HttpHeaders h = new HttpHeaders();
        if (v != null) h.set("Authorization", v);
        h.set("Content-Type", "application/json");
        return h;
    }

    private HttpHeaders ok() {
        return bearer("Bearer router-token");
    }

    private UUID clinic(String region) {
        UUID t = UUID.randomUUID();
        jdbc.update("INSERT INTO tenant_directory (tenant_id, region_code, cell) VALUES (?, ?, ?)", t, region, region);
        return t;
    }

    private int status(String url, HttpMethod m, HttpHeaders h, String body) {
        return rest.exchange(url, m, new HttpEntity<>(body, h), String.class).getStatusCode().value();
    }

    // O18-01 / O18-02
    @Test
    void slaNeverLandsOnAWeekendAndStartingOnANonWorkingDayCountsFromTheNextWorkingDay() {
        for (String region : List.of("in", "sa", "ksa", "ae")) {
            for (LocalDate d = LocalDate.of(2026, 12, 1); d.isBefore(LocalDate.of(2026, 12, 15)); d = d.plusDays(1)) {
                LocalDate due = BusinessCalendar.addBusinessDays(region, d, 10);
                assertTrue(BusinessCalendar.working(region, due), region + " " + d + " -> " + due + " is a weekend day");
                assertEquals(10, BusinessCalendar.businessDaysBetween(region, d, due), region + " " + d);
            }
        }
        // Saturday 5 Dec 2026, India: Mon 7 is day 1 ... Fri 18 is day 10
        assertEquals(LocalDate.of(2026, 12, 18), BusinessCalendar.addBusinessDays("in", LocalDate.of(2026, 12, 5), 10));
        // Friday 4 Dec 2026, Saudi: Sun 6 is day 1, Thu 17 is day 10
        assertEquals(LocalDate.of(2026, 12, 17), BusinessCalendar.addBusinessDays("sa", LocalDate.of(2026, 12, 4), 10));
        assertEquals(DayOfWeek.THURSDAY, BusinessCalendar.addBusinessDays("ksa", LocalDate.of(2026, 12, 4), 10).getDayOfWeek());
        assertEquals(0, BusinessCalendar.businessDaysBetween("in", LocalDate.of(2026, 12, 5), LocalDate.of(2026, 12, 6))); // Sat -> Sun
        assertEquals(0, BusinessCalendar.businessDaysBetween("sa", LocalDate.of(2026, 12, 4), LocalDate.of(2026, 12, 5))); // Fri -> Sat
        assertEquals(1, BusinessCalendar.businessDaysBetween("sa", LocalDate.of(2026, 12, 5), LocalDate.of(2026, 12, 6))); // Sat -> Sun is a Saudi working day
    }

    // O18-03
    @Test
    void everyVerbRefusesAMissingWrongOrNonBearerCredential() {
        UUID t = clinic("in");
        ResponseEntity<Map<String, Object>> c = rest.exchange(BASE, HttpMethod.POST, new HttpEntity<>(Map.of("tenantId", t), ok()), MAP);
        String id = String.valueOf(c.getBody().get("caseId"));
        for (String h : new String[] {null, "Bearer wrong", "Basic router-token", "router-token", "Bearer ", "bearer router-token", "Bearer router-token-x"}) {
            assertEquals(401, status(BASE, HttpMethod.GET, bearer(h), null), "GET " + h);
            assertEquals(401, status(BASE, HttpMethod.POST, bearer(h), "{\"tenantId\":\"" + t + "\"}"), "POST " + h);
            assertEquals(401, status(BASE + "/" + id, HttpMethod.PATCH, bearer(h), "{\"note\":\"x\"}"), "PATCH " + h);
        }
        assertEquals("", String.valueOf(jdbc.queryForObject("SELECT coalesce(notes,'') FROM whatsapp_onboarding_cases WHERE tenant_id = ?", String.class, t)));
    }

    // O18-04
    @Test
    void badInputIsA4xxNever500() {
        UUID t = clinic("in");
        String id = String.valueOf(rest.exchange(BASE, HttpMethod.POST, new HttpEntity<>(Map.of("tenantId", t), ok()), MAP).getBody().get("caseId"));
        assertEquals(400, status(BASE, HttpMethod.POST, ok(), "{}"));
        assertEquals(400, status(BASE, HttpMethod.POST, ok(), "{\"tenantId\":\"nope\"}"));
        assertEquals(400, status(BASE, HttpMethod.POST, ok(), "not json"));
        assertEquals(400, status(BASE, HttpMethod.POST, ok(), null));
        assertEquals(400, status(BASE + "/" + id, HttpMethod.PATCH, ok(), "{\"step\":\"warp\"}"));
        assertEquals(400, status(BASE + "/" + id, HttpMethod.PATCH, ok(), "{\"note\":\"" + "n".repeat(2001) + "\"}"));
        assertEquals(400, status(BASE + "/" + id, HttpMethod.PATCH, ok(), "{\"ownerOperatorId\":\"nope\"}"));
        assertEquals(400, status(BASE + "/not-a-uuid", HttpMethod.PATCH, ok(), "{}"));
        assertEquals(404, status(BASE + "/" + UUID.randomUUID(), HttpMethod.PATCH, ok(), "{}"));
        assertEquals(400, status(BASE + "?status=bogus", HttpMethod.GET, ok(), null));
        assertEquals(400, status(BASE + "?cursor=abc", HttpMethod.GET, ok(), null));
        assertEquals(400, status(BASE + "?cursor=99999999999999", HttpMethod.GET, ok(), null));
        assertEquals(200, status(BASE + "?cursor=-5", HttpMethod.GET, ok(), null));
        assertEquals(200, status(BASE + "?region=%27%3B%20drop%20table%20x", HttpMethod.GET, ok(), null));
        assertEquals(200, status(BASE + "/" + id, HttpMethod.PATCH, ok(), "{\"note\":\"" + "n".repeat(2000) + "\"}")); // boundary
    }

    // O18-05 / O18-06
    @Test
    void stepsMoveOneForwardOnly_sameStepIsANoOp_backwardAndSkipAre409() {
        UUID t = clinic("in");
        String id = String.valueOf(rest.exchange(BASE, HttpMethod.POST, new HttpEntity<>(Map.of("tenantId", t), ok()), MAP).getBody().get("caseId"));
        String u = BASE + "/" + id;
        assertEquals(200, status(u, HttpMethod.PATCH, ok(), "{\"step\":\"docs\"}"));
        assertEquals(200, status(u, HttpMethod.PATCH, ok(), "{\"step\":\"business_verified\"}"));
        assertEquals(200, status(u, HttpMethod.PATCH, ok(), "{\"step\":\"business_verified\"}")); // replay
        assertEquals(409, status(u, HttpMethod.PATCH, ok(), "{\"step\":\"docs\"}"));
        assertEquals(409, status(u, HttpMethod.PATCH, ok(), "{\"step\":\"number_registered\"}"));
        assertEquals(409, status(u, HttpMethod.PATCH, ok(), "{\"step\":\"active\"}"));
        for (String s : List.of("display_name", "number_registered", "templates_approved", "active")) {
            assertEquals(200, status(u, HttpMethod.PATCH, ok(), "{\"step\":\"" + s + "\"}"), s);
        }
        assertEquals(409, status(u, HttpMethod.PATCH, ok(), "{\"step\":\"templates_approved\"}")); // an active case cannot be reopened
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM whatsapp_onboarding_cases WHERE tenant_id = ? AND activated_at IS NOT NULL", Long.class, t));
    }

    // O18-07
    @Test
    void amberFlagsAtEightBusinessDaysNotSevenAndWeekendsDoNotCount() {
        UUID a = clinic("in"), b = clinic("in");
        for (UUID t : List.of(a, b)) rest.exchange(BASE, HttpMethod.POST, new HttpEntity<>(Map.of("tenantId", t), ok()), MAP);
        // started Fri 6 Nov 2026
        jdbc.update("UPDATE whatsapp_onboarding_cases SET started_at = '2026-11-06T09:00:00Z' WHERE tenant_id IN (?, ?)", a, b);
        cases.flagAmber(LocalDate.of(2026, 11, 17)); // Tue: 5 working days since Fri (9,10,11,12,13 ... 16, 17 = 7)
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM whatsapp_onboarding_cases WHERE amber_flagged_at IS NULL AND tenant_id = ?", Long.class, a), "7 working days: not amber");
        cases.flagAmber(LocalDate.of(2026, 11, 18)); // Wed: 8
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM whatsapp_onboarding_cases WHERE amber_flagged_at IS NULL AND tenant_id = ?", Long.class, a), "8 working days: amber");
    }

    // O18-08: spec says "past 8 business days without verification"
    @Test
    void aCaseThatIsAlreadyBusinessVerifiedIsNotFlaggedAmberForMissingVerification() {
        UUID t = clinic("in");
        rest.exchange(BASE, HttpMethod.POST, new HttpEntity<>(Map.of("tenantId", t), ok()), MAP);
        String id = String.valueOf(jdbc.queryForObject("SELECT id FROM whatsapp_onboarding_cases WHERE tenant_id = ?", String.class, t));
        assertEquals(200, status(BASE + "/" + id, HttpMethod.PATCH, ok(), "{\"step\":\"business_verified\"}"));
        jdbc.update("UPDATE whatsapp_onboarding_cases SET started_at = now() - interval '20 days' WHERE tenant_id = ?", t);
        cases.flagAmber(LocalDate.now(java.time.ZoneOffset.UTC));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM whatsapp_onboarding_cases WHERE amber_flagged_at IS NULL AND tenant_id = ?", Long.class, t),
                "verified case flagged amber although the spec says 'without verification'");
    }

    // O18-09
    @Test
    void aSenderActivatedEventForAClinicNotInTheDirectoryDoesNotInventACaseInAGuessedRegion() throws Exception {
        UUID ghost = UUID.randomUUID();
        String ce = "{\"specversion\":\"1.0\",\"id\":\"qb-ghost:" + ghost + "\",\"type\":\"comms.sender.activated.v1\",\"tenantid\":\"" + ghost
                + "\",\"data\":{\"tenantId\":\"" + ghost + "\",\"senderAccountId\":\"" + UUID.randomUUID() + "\",\"at\":\"2026-12-04T10:00:00Z\",\"version\":1}}";
        valkey.opsForStream().add(StreamRecords.string(Map.of("ce", ce)).withStreamKey("ev:in:comms"));
        Thread.sleep(4000);
        Long n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_onboarding_cases WHERE tenant_id = ?", Long.class, ghost);
        if (n == 1L) {
            assertNotEquals("in", jdbc.queryForObject("SELECT region_code FROM whatsapp_onboarding_cases WHERE tenant_id = ?", String.class, ghost),
                    "a case for an unknown clinic was created with the hard-coded default region 'in'");
        }
    }

    // O18-10 / O18-11
    @Test
    void statsAreSeparatePerRegion_andPagingGives50ThenTheRest() {
        UUID in1 = clinic("in"), sa1 = clinic("sa");
        for (UUID t : List.of(in1, sa1)) rest.exchange(BASE, HttpMethod.POST, new HttpEntity<>(Map.of("tenantId", t), ok()), MAP);
        jdbc.update("UPDATE whatsapp_onboarding_cases SET started_at = '2026-11-02T08:00:00Z', step='active', activated_at = '2026-11-04T08:00:00Z' WHERE tenant_id = ?", in1);
        jdbc.update("UPDATE whatsapp_onboarding_cases SET started_at = '2026-11-02T08:00:00Z', step='active', activated_at = '2026-11-04T08:00:00Z' WHERE tenant_id = ?", sa1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> stats = (List<Map<String, Object>>) rest.exchange(BASE, HttpMethod.GET, new HttpEntity<>(ok()), MAP).getBody().get("stats");
        assertTrue(stats.stream().map(s -> s.get("region")).toList().containsAll(List.of("IN", "SA")));

        for (int i = 0; i < 51; i++) rest.exchange(BASE, HttpMethod.POST, new HttpEntity<>(Map.of("tenantId", clinic("pg")), ok()), MAP);
        Map<String, Object> p1 = rest.exchange(BASE + "?region=pg", HttpMethod.GET, new HttpEntity<>(ok()), MAP).getBody();
        assertEquals(50, ((List<?>) p1.get("items")).size());
        assertEquals("50", p1.get("nextCursor"));
        Map<String, Object> p2 = rest.exchange(BASE + "?region=PG&cursor=50", HttpMethod.GET, new HttpEntity<>(ok()), MAP).getBody();
        assertEquals(1, ((List<?>) p2.get("items")).size());
        assertEquals(null, p2.get("nextCursor"));
        assertFalse(((List<?>) p2.get("items")).isEmpty());
    }
}

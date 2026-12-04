package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** S29 QA t3 (ACC-047): OTP abuse, reuse, expiry, cross-site and tampered sessions, household scoping, idempotency, hostile input. Synthetic data only. */
class S29QaAcc047EdgeTest extends EdgeTestBase {

    @Autowired TestRestTemplate rest;
    final UUID tenantA = UUID.randomUUID(), tenantB = UUID.randomUUID(), docA = UUID.randomUUID(), docB = UUID.randomUUID();
    static final String PHONE = "+919876543210";

    @BeforeEach
    void sites() {
        valkey.keys("edge:rl:*").forEach(valkey::delete);
        UP.sites.put("clinic-a", Acc047BrandedSiteTest.site(tenantA, "Clinic A", List.of("https://a.example"), docA, "Dr A"));
        UP.sites.put("clinic-b", Acc047BrandedSiteTest.site(tenantB, "Clinic B", List.of(), docB, "Dr B"));
    }

    ResponseEntity<String> get(String path, String auth) {
        var h = new HttpHeaders();
        if (auth != null) h.set("Authorization", auth);
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(h), String.class);
    }

    ResponseEntity<String> post(String path, String json, String auth, String key, String xff) {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (auth != null) h.set("Authorization", auth);
        if (key != null) h.set("Idempotency-Key", key);
        if (xff != null) h.set("X-Forwarded-For", xff);
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(json, h), String.class);
    }

    ResponseEntity<String> otp(String slug, String phone) {
        return post("/public/v1/auth/otp/request", "{\"phone\":\"" + phone + "\",\"siteSlug\":\"" + slug + "\"}", null, null, null);
    }

    String challengeOf(ResponseEntity<String> r) {
        Matcher m = Pattern.compile("\"challengeId\":\"([0-9a-f-]{36})\"").matcher(r.getBody());
        assertTrue(m.find(), r.getBody());
        return m.group(1);
    }

    String lastCode() {
        Matcher m = Pattern.compile("code is (\\d{6})").matcher(UP.sms.get(UP.sms.size() - 1));
        assertTrue(m.find());
        return m.group(1);
    }

    ResponseEntity<String> verify(String slug, String challenge, String code) {
        return post("/public/v1/auth/otp/verify", "{\"siteSlug\":\"" + slug + "\",\"challengeId\":\"" + challenge + "\",\"code\":" + (code == null ? "null" : "\"" + code + "\"") + "}", null, null, null);
    }

    String session(String slug) {
        String c = challengeOf(otp(slug, PHONE));
        var r = verify(slug, c, lastCode());
        assertEquals(200, r.getStatusCode().value(), r.getBody());
        Matcher m = Pattern.compile("\"session\":\"([^\"]+)\"").matcher(r.getBody());
        assertTrue(m.find());
        return m.group(1);
    }

    String slot() {
        return Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES).toString();
    }

    String book(UUID doc, String slot, String ref) {
        return "{\"siteSlug\":\"clinic-a\",\"doctorId\":\"" + doc + "\",\"slotStart\":\"" + slot + "\"" + (ref == null ? "" : ",\"forPatientRef\":\"" + ref + "\"") + "}";
    }

    // T3-047-01
    @Test
    void hostileOtpRequestsNeverGive500() {
        for (String body : new String[]{"{}", "{\"siteSlug\":\"clinic-a\"}", "{\"siteSlug\":\"clinic-a\",\"phone\":\"12\"}",
                "{\"siteSlug\":\"clinic-a\",\"phone\":\"" + "9".repeat(40) + "\"}", "{\"siteSlug\":\"clinic-a\",\"phone\":\"abc\"}",
                "{\"siteSlug\":\"../etc\",\"phone\":\"+919876543210\"}", "{\"siteSlug\":null,\"phone\":null}", "[]", "not json", ""}) {
            int s = post("/public/v1/auth/otp/request", body, null, null, null).getStatusCode().value();
            assertTrue(s >= 400 && s < 500, body + " -> " + s);
        }
        assertEquals(0, UP.sms.size(), "no code sent for any hostile request");
    }

    // T3-047-02
    @Test
    void verifyWithNullShortOrJunkCodeIs401_neverACrash() {
        String c = challengeOf(otp("clinic-a", PHONE));
        for (String code : new String[]{null, "", "1", "12345", "1234567", " ", "abcdef", "' OR 1=1 --"}) {
            int s = verify("clinic-a", c, code).getStatusCode().value();
            assertTrue(s == 401 || s == 429, "code=" + code + " -> " + s);
        }
        assertEquals(401, verify("clinic-a", "not-a-uuid", "123456").getStatusCode().value());
        assertEquals(401, verify("clinic-a", null, "123456").getStatusCode().value());
    }

    // T3-047-03: a verified challenge cannot be replayed with the right code
    @Test
    void aUsedChallengeCannotBeReplayed() {
        String c = challengeOf(otp("clinic-a", PHONE));
        String code = lastCode();
        assertEquals(200, verify("clinic-a", c, code).getStatusCode().value());
        assertEquals(401, verify("clinic-a", c, code).getStatusCode().value());
    }

    // T3-047-04: site A's challenge with the right code on site B is refused, same body as a wrong code
    @Test
    void aChallengeOfOneClinicNeverVerifiesOnAnother() {
        String c = challengeOf(otp("clinic-a", PHONE));
        String code = lastCode();
        var cross = verify("clinic-b", c, code);
        assertEquals(401, cross.getStatusCode().value());
        assertEquals(verify("clinic-b", UUID.randomUUID().toString(), code).getBody(), cross.getBody());
        assertEquals(200, verify("clinic-a", c, code).getStatusCode().value(), "the real clinic still works (the failed cross-try burned nothing)");
    }

    // T3-047-05: expired challenge and expired session
    @Test
    void expiredChallengeAndExpiredSessionAreRefused() {
        String c = challengeOf(otp("clinic-a", PHONE));
        String code = lastCode();
        superuser().update("update otp_challenges set expires_at = now() - interval '1 minute' where id = ?::uuid", c);
        assertEquals(401, verify("clinic-a", c, code).getStatusCode().value());
        UP.households.put(Acc047BrandedSiteTest.sha("919876543210"), List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self")));
        String s = session("clinic-a");
        assertEquals(200, get("/public/v1/sites/clinic-a/members", "Bearer " + s).getStatusCode().value());
        superuser().update("update otp_challenges set session_expires_at = now() - interval '1 second' where verified_at is not null");
        assertEquals(401, get("/public/v1/sites/clinic-a/members", "Bearer " + s).getStatusCode().value());
    }

    // T3-047-06: tampered, empty and malformed bearer values
    @Test
    void tamperedSessionsAre401() {
        UP.households.put(Acc047BrandedSiteTest.sha("919876543210"), List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self")));
        String s = session("clinic-a");
        String[] p = s.split("\\.");
        for (String bad : new String[]{"Bearer ", "Bearer", "Basic " + s, "Bearer " + s + "x", "Bearer " + p[0] + "." + p[1] + ".",
                "Bearer " + tenantB + "." + p[1] + "." + p[2], "Bearer " + p[0] + "." + UUID.randomUUID() + "." + p[2], "Bearer a.b.c", "Bearer " + s + ".extra"}) {
            assertEquals(401, get("/public/v1/sites/clinic-a/members", bad).getStatusCode().value(), bad);
        }
        assertEquals(401, get("/public/v1/sites/clinic-a/members", null).getStatusCode().value());
    }

    // T3-047-07: a patientRef outside the caller's household is refused before Core is told anything
    @Test
    void bookingForSomeoneOutsideTheHouseholdIs404_andCoreIsNeverCalled() {
        UP.households.put(Acc047BrandedSiteTest.sha("919876543210"), List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self")));
        String s = "Bearer " + session("clinic-a");
        var r = post("/public/v1/bookings", book(docA, slot(), "ref-someone-else"), s, "k1", null);
        assertEquals(404, r.getStatusCode().value());
        assertEquals(0, UP.bookCalls.size());
        assertFalse(r.getBody().contains("ref-1"), "the answer does not list the real household");
    }

    // T3-047-08: two household members and no forPatientRef must ask, not guess
    @Test
    void severalMembersAndNoChoiceIs400() {
        UP.households.put(Acc047BrandedSiteTest.sha("919876543210"), List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self"), FakeUpstreams.member("ref-2", "Ravi", 5, "dependent")));
        String s = "Bearer " + session("clinic-a");
        assertEquals(400, post("/public/v1/bookings", book(docA, slot(), null), s, "k1", null).getStatusCode().value());
        assertEquals(0, UP.bookCalls.size());
    }

    // T3-047-09: the same client Idempotency-Key reaches Core as the same key; a new one as a new key; the key is not shared across phones
    @Test
    void idempotencyKeyIsStableAndPerCaller() {
        UP.households.put(Acc047BrandedSiteTest.sha("919876543210"), List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self")));
        UP.households.put(Acc047BrandedSiteTest.sha("919876543211"), List.of(FakeUpstreams.member("ref-9", "Dev", 40, "self")));
        String s1 = "Bearer " + session("clinic-a");
        String c2 = challengeOf(otp("clinic-a", "+919876543211"));
        var v2 = verify("clinic-a", c2, lastCode());
        Matcher m = Pattern.compile("\"session\":\"([^\"]+)\"").matcher(v2.getBody());
        assertTrue(m.find());
        String s2 = "Bearer " + m.group(1);
        String sl = slot();
        assertEquals(201, post("/public/v1/bookings", book(docA, sl, null), s1, "same", null).getStatusCode().value());
        assertEquals(201, post("/public/v1/bookings", book(docA, sl, null), s1, "same", null).getStatusCode().value());
        assertEquals(201, post("/public/v1/bookings", book(docA, sl, null), s2, "same", null).getStatusCode().value());
        String k0 = UP.bookCalls.get(0).split("\\|")[0], k1 = UP.bookCalls.get(1).split("\\|")[0], k2 = UP.bookCalls.get(2).split("\\|")[0];
        assertEquals(k0, k1);
        assertFalse(k0.equals(k2), "another caller's identical client key must not collide in Core");
    }

    // T3-047-10: garbage slot, oversize key, unknown doctor
    @Test
    void badBookingInputIs4xx() {
        UP.households.put(Acc047BrandedSiteTest.sha("919876543210"), List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self")));
        String s = "Bearer " + session("clinic-a");
        assertEquals(400, post("/public/v1/bookings", book(docA, "tomorrow-ish", null), s, "k", null).getStatusCode().value());
        assertEquals(400, post("/public/v1/bookings", book(docA, slot(), null), s, "k".repeat(65), null).getStatusCode().value());
        assertEquals(404, post("/public/v1/bookings", book(UUID.randomUUID(), slot(), null), s, "k", null).getStatusCode().value());
        assertEquals(404, post("/public/v1/bookings", book(docB, slot(), null), s, "k", null).getStatusCode().value(), "another clinic's doctor");
        int st = post("/public/v1/bookings", "{\"siteSlug\":\"clinic-a\",\"doctorId\":null,\"slotStart\":null}", s, "k", null).getStatusCode().value();
        assertTrue(st >= 400 && st < 500, "null fields -> " + st);
        assertEquals(0, UP.bookCalls.size());
    }

    // T3-047-12: a spoofed X-Forwarded-For does not buy a fresh per-IP allowance
    @Test
    void forwardedForSpoofDoesNotDodgeTheIpLimit() {
        for (int i = 0; i < 20; i++) {
            assertEquals(202, post("/public/v1/auth/otp/request", "{\"phone\":\"+9190000" + String.format("%05d", i) + "\",\"siteSlug\":\"clinic-a\"}", null, null, "10.1.1." + i).getStatusCode().value());
        }
        assertEquals(429, post("/public/v1/auth/otp/request", "{\"phone\":\"+919111111111\",\"siteSlug\":\"clinic-a\"}", null, null, "203.0.113.77").getStatusCode().value());
    }

    // T3-047-13: availability with hostile query values is 4xx, never 500
    @Test
    void availabilityHostileQueryIs4xx() {
        for (String q : new String[]{"doctorId=nope&date=2026-01-01", "doctorId=" + docA + "&date=garbage", "doctorId=" + docA + "&date=2026-13-45", "doctorId=" + docA}) {
            int s = get("/public/v1/sites/clinic-a/availability?" + q, null).getStatusCode().value();
            assertTrue(s >= 400 && s < 500, q + " -> " + s);
        }
    }

    // T3-047-14: no PHI/phone/code in any URL the page calls, and OTP/booking answers carry no phone
    @Test
    void phoneAndCodeNeverAppearInAnswersOrCoreRoutes() {
        UP.households.put(Acc047BrandedSiteTest.sha("919876543210"), List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self")));
        var req = otp("clinic-a", PHONE);
        assertFalse(req.getBody().contains("9876543210") || req.getBody().contains(lastCode()));
        String s = session("clinic-a");
        post("/public/v1/bookings", book(docA, slot(), null), "Bearer " + s, "k1", null);
        for (String path : UP.corePaths) assertFalse(path.contains("9876543210") || path.contains(s), "raw phone or session in a Core URL: " + path);
    }
}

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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ACC-047: the branded booking page and widget: tenant-isolated public reads, OTP limits, booking through Core's ACC-009 route, frame-ancestors, caching. */
class Acc047BrandedSiteTest extends EdgeTestBase {

    @Autowired TestRestTemplate rest;

    final UUID tenantA = UUID.randomUUID(), tenantB = UUID.randomUUID();
    final UUID docA = UUID.randomUUID(), docB = UUID.randomUUID();

    @BeforeEach
    void sites() {
        valkey.keys("edge:rl:*").forEach(valkey::delete); // the shared context counts per minute; every test starts from zero
        UP.sites.put("clinic-a", site(tenantA, "Clinic A", List.of("https://a.example"), docA, "Dr A"));
        UP.sites.put("clinic-b", site(tenantB, "Clinic B", List.of(), docB, "Dr B"));
    }

    static String site(UUID tenant, String name, List<String> origins, UUID doctor, String doctorName) {
        return "{\"tenantId\":\"" + tenant + "\",\"clinicName\":\"" + name + "\",\"timeZone\":\"Asia/Kolkata\",\"logoUrl\":\"https://cdn.example/logo.png\","
                + "\"theme\":{\"primary\":\"#112233\"},\"introText\":\"Welcome\",\"languages\":[\"en\",\"hi\"],"
                + "\"allowedEmbedOrigins\":" + origins.stream().map(o -> "\"" + o + "\"").toList() + ",\"doctors\":[{\"doctorId\":\"" + doctor + "\",\"name\":\"" + doctorName + "\"}]}";
    }

    static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    ResponseEntity<String> get(String path, String auth) {
        var h = new HttpHeaders();
        if (auth != null) h.set("Authorization", "Bearer " + auth);
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(h), String.class);
    }

    ResponseEntity<String> post(String path, String json, String auth, String key) {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (auth != null) h.set("Authorization", "Bearer " + auth);
        if (key != null) h.set("Idempotency-Key", key);
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(json, h), String.class);
    }

    ResponseEntity<String> otp(String slug, String phone) {
        return post("/public/v1/auth/otp/request", "{\"phone\":\"" + phone + "\",\"siteSlug\":\"" + slug + "\"}", null, null);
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

    String verify(String slug, String challenge, String code, int expect) {
        var r = post("/public/v1/auth/otp/verify", "{\"siteSlug\":\"" + slug + "\",\"challengeId\":\"" + challenge + "\",\"code\":\"" + code + "\"}", null, null);
        assertEquals(expect, r.getStatusCode().value(), r.getBody());
        assertEquals("no-store", r.getHeaders().getCacheControl());
        Matcher m = Pattern.compile("\"session\":\"([^\"]+)\"").matcher(r.getBody());
        return m.find() ? m.group(1) : null;
    }

    String sessionFor(String slug, String phone) {
        String c = challengeOf(otp(slug, phone));
        return verify(slug, c, lastCode(), 200);
    }

    @Test
    void pageShowsOnlyThatClinicsDoctorsAndBrandingAndIsCacheable_withoutAnyAggregatorListing() {
        var r = get("/public/v1/sites/clinic-a", null);
        assertEquals(200, r.getStatusCode().value());
        assertTrue(r.getBody().contains("Dr A") && r.getBody().contains("Clinic A") && r.getBody().contains("#112233"));
        assertFalse(r.getBody().contains("Dr B") || r.getBody().contains("Clinic B") || r.getBody().contains("Nabd"), "PW-12: no other clinic, no Nabd promotion");
        assertFalse(r.getBody().contains(tenantA.toString()) || r.getBody().contains("a.example") || r.getBody().contains("allowed"), "no tenant id, no embed allow-list");
        assertTrue(r.getHeaders().getCacheControl().startsWith("public, max-age="));
        assertEquals(404, get("/public/v1/sites/unknown-clinic", null).getStatusCode().value());
        assertEquals(404, get("/public/v1/sites/Bad_Slug", null).getStatusCode().value());
    }

    @Test
    void availabilityIsOnlyForTheSitesOwnShownDoctors() {
        UP.slotsByDoctor.put(docA.toString(), "[\"" + Instant.now().plus(1, ChronoUnit.DAYS) + "\"]");
        UP.slotsByDoctor.put(docB.toString(), "[\"" + Instant.now().plus(1, ChronoUnit.DAYS) + "\"]");
        String day = java.time.LocalDate.now().toString();
        var ok = get("/public/v1/sites/clinic-a/availability?doctorId=" + docA + "&date=" + day, null);
        assertEquals(200, ok.getStatusCode().value());
        assertTrue(ok.getHeaders().getCacheControl().startsWith("public"));
        assertEquals(404, get("/public/v1/sites/clinic-a/availability?doctorId=" + docB + "&date=" + day, null).getStatusCode().value(), "another clinic's doctor");
    }

    @Test
    void sixthOtpRequestForAPhoneInAnHourIs429() {
        for (int i = 0; i < 5; i++) assertEquals(202, otp("clinic-a", "+91 98765 43210").getStatusCode().value());
        var r = otp("clinic-a", "+919876543210");
        assertEquals(429, r.getStatusCode().value());
        assertNotNull(r.getHeaders().getFirst("Retry-After"));
        assertEquals(5, UP.sms.size(), "nothing is sent past the limit");
        assertEquals(202, otp("clinic-a", "+919000000001").getStatusCode().value(), "another phone is unaffected");
    }

    @Test
    void twentyFirstOtpRequestFromAnIpInAnHourIs429() {
        for (int i = 0; i < 20; i++) assertEquals(202, otp("clinic-a", "+9190000" + String.format("%05d", i)).getStatusCode().value(), "request " + i);
        assertEquals(429, otp("clinic-a", "+919111111111").getStatusCode().value());
    }

    @Test
    void theAnswerNeverSaysWhetherANumberHasARecord() {
        UP.households.put(sha("919876543210"), List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self")));
        var known = otp("clinic-a", "+919876543210");
        var unknown = otp("clinic-a", "+919123456780");
        assertEquals(202, known.getStatusCode().value());
        assertEquals(202, unknown.getStatusCode().value());
        assertEquals(known.getBody().replaceAll("[0-9a-f-]{36}", "X"), unknown.getBody().replaceAll("[0-9a-f-]{36}", "X"));
        assertEquals(2, UP.sms.size(), "a code goes to both");
        String wrong = "{\"siteSlug\":\"clinic-a\",\"challengeId\":\"%s\",\"code\":\"000000\"}";
        var w1 = post("/public/v1/auth/otp/verify", wrong.formatted(challengeOf(known)), null, null);
        var w2 = post("/public/v1/auth/otp/verify", wrong.formatted(UUID.randomUUID()), null, null);
        assertEquals(401, w1.getStatusCode().value());
        assertEquals(w1.getBody(), w2.getBody(), "wrong code and unknown challenge are the same answer");
    }

    @Test
    void fiveWrongCodesLockTheChallengeAndACodeWorksOnce() {
        String c = challengeOf(otp("clinic-a", "+919876543210"));
        String good = lastCode();
        String bad = good.equals("000000") ? "111111" : "000000";
        for (int i = 0; i < 5; i++) verify("clinic-a", c, bad, 401);
        verify("clinic-a", c, good, 429);
        String c2 = challengeOf(otp("clinic-a", "+919876543211"));
        assertNotNull(verify("clinic-a", c2, lastCode(), 200));
        verify("clinic-a", c2, lastCode(), 401);
    }

    @Test
    void bookingReachesCoreOnTheWebAndWidgetChannelsAndFollowsThePolicy() {
        UP.households.put(sha("919876543210"), List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self")));
        String session = sessionFor("clinic-a", "+919876543210");
        var members = get("/public/v1/sites/clinic-a/members", session);
        assertEquals(200, members.getStatusCode().value());
        assertTrue(members.getBody().contains("Asha"));
        assertEquals("no-store", members.getHeaders().getCacheControl());
        String slot = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES).toString();
        String body = "{\"siteSlug\":\"clinic-a\",\"doctorId\":\"" + docA + "\",\"slotStart\":\"" + slot + "\",\"via\":\"web\"}";
        var confirmed = post("/public/v1/bookings", body, session, "k1");
        assertEquals(201, confirmed.getStatusCode().value(), confirmed.getBody());
        assertTrue(confirmed.getBody().contains("CONFIRMED"));
        assertEquals("no-store", confirmed.getHeaders().getCacheControl(), "the booking write is never cached");
        assertTrue(UP.bookCalls.get(0).contains("\"channel\":\"web\"") && UP.bookCalls.get(0).contains("ref-1"));
        UP.bookMode = "requested";
        var requested = post("/public/v1/bookings", body.replace("\"web\"", "\"widget\""), session, "k2");
        assertTrue(requested.getBody().contains("REQUESTED"), "the clinic's policy decides, as on WhatsApp");
        assertTrue(UP.bookCalls.get(1).contains("\"channel\":\"widget\""));
        UP.bookMode = "taken";
        assertEquals(409, post("/public/v1/bookings", body, session, "k3").getStatusCode().value());
        assertEquals(401, post("/public/v1/bookings", body, null, "k4").getStatusCode().value());
        assertEquals(400, post("/public/v1/bookings", body, session, null).getStatusCode().value());
    }

    @Test
    void aSessionFromAnotherClinicIsRefused() {
        UP.households.put(sha("919876543210"), List.of(FakeUpstreams.member("ref-1", "Asha", 30, "self")));
        String sessionA = sessionFor("clinic-a", "+919876543210");
        assertEquals(401, get("/public/v1/sites/clinic-b/members", sessionA).getStatusCode().value());
        String body = "{\"siteSlug\":\"clinic-b\",\"doctorId\":\"" + docB + "\",\"slotStart\":\"" + Instant.now().plus(1, ChronoUnit.DAYS) + "\"}";
        assertEquals(401, post("/public/v1/bookings", body, sessionA, "k1").getStatusCode().value());
        assertEquals(0, UP.bookCalls.size());
    }

    @Test
    void aNumberWithNoRecordCannotBookYet() {
        String session = sessionFor("clinic-a", "+919000000009");
        String body = "{\"siteSlug\":\"clinic-a\",\"doctorId\":\"" + docA + "\",\"slotStart\":\"" + Instant.now().plus(1, ChronoUnit.DAYS) + "\"}";
        var r = post("/public/v1/bookings", body, session, "k1");
        assertEquals(409, r.getStatusCode().value());
        assertTrue(r.getBody().contains("NOT_REGISTERED"));
    }

    @Test
    void embedIsFramableOnlyByTheClinicsAllowedOriginsAndThePageByNobody() {
        var allowed = get("/public/v1/sites/clinic-a/embed", null);
        assertEquals(200, allowed.getStatusCode().value());
        String csp = allowed.getHeaders().getFirst("Content-Security-Policy");
        assertTrue(csp.contains("frame-ancestors https://a.example"), csp);
        assertFalse(csp.contains("*"));
        assertNull(allowed.getHeaders().getFirst("X-Frame-Options"));
        assertTrue(get("/public/v1/sites/clinic-b/embed", null).getHeaders().getFirst("Content-Security-Policy").contains("frame-ancestors 'none'"), "no origins listed: nobody");
        var page = get("/b/clinic-a", null);
        assertEquals(200, page.getStatusCode().value());
        assertTrue(page.getHeaders().getFirst("Content-Security-Policy").contains("frame-ancestors 'none'"));
        assertEquals(404, get("/b/unknown-clinic", null).getStatusCode().value());
        assertEquals(404, get("/public/v1/sites/unknown-clinic/embed", null).getStatusCode().value());
        var js = get("/public/v1/widget.js", null);
        assertEquals(200, js.getStatusCode().value());
        assertTrue(js.getBody().contains("data-site") && js.getHeaders().getCacheControl().startsWith("public"));
    }

    @Test
    void noRawPhoneIsStoredOnlyHashes() {
        otp("clinic-a", "+919876543210");
        String stored = superuser().queryForObject("select string_agg(t::text, ' ') from otp_challenges t", String.class);
        assertFalse(stored.contains("9876543210"));
        assertTrue(superuser().queryForObject("select count(*) from otp_challenges where phone_hash = ?", Integer.class, sha("919876543210")) > 0);
    }

    private static void assertNull(Object o) {
        org.junit.jupiter.api.Assertions.assertNull(o);
    }
}

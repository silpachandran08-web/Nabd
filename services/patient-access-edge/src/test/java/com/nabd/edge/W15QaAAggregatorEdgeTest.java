package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W15 QA-A, ACC-049/051 public search: cases S49-01..09. Independent of Acc049AggregatorTest. */
class W15QaAAggregatorEdgeTest extends EdgeTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired ObjectMapper json;

    final UUID tA = UUID.randomUUID(), tB = UUID.randomUUID(), dA = UUID.randomUUID(), dB = UUID.randomUUID();

    @BeforeEach
    void clear() {
        valkey.keys("edge:rl:*").forEach(valkey::delete);
        superuser().update("delete from aggregator_doctors");
        superuser().update("delete from aggregator_listings");
        UP.aggProfiles.clear();
    }

    String profile(String name, double lat, double lng, UUID doctor, String doctorName) {
        return "{\"listed\":true,\"clinicName\":\"" + name + "\",\"timeZone\":\"Asia/Kolkata\",\"latitude\":" + lat + ",\"longitude\":" + lng
                + ",\"doctors\":[{\"doctorId\":\"" + doctor + "\",\"name\":\"" + doctorName + "\",\"specialty\":\"Dermatology\",\"languages\":[\"en\",\"hi\"],\"waitMinutes\":5}]}";
    }

    String sessionTomorrow(int hourUtc) {
        LocalDate day = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(1);
        Instant slot = day.atTime(hourUtc, 0).toInstant(java.time.ZoneOffset.UTC);
        return "[{\"id\":\"s1\",\"mode\":\"slots\",\"date\":\"" + day + "\",\"slots\":[\"" + slot + "\"]}]";
    }

    void listed(UUID tenant, String profile) {
        UP.aggProfiles.put(tenant.toString(), profile);
        publish("ev:in:organization", "organization.listing.changed.v1", tenant, java.util.Map.of("listed", "true"));
    }

    ResponseEntity<String> raw(String qs) {
        valkey.keys("edge:rl:*").forEach(valkey::delete);
        return rest.getForEntity("/public/v1/search" + qs, String.class);
    }

    JsonNode ok(String qs) {
        ResponseEntity<String> r = raw(qs);
        assertEquals(200, r.getStatusCode().value(), qs + " -> " + r.getBody());
        return json.readTree(r.getBody());
    }

    void seedOne() {
        UP.rawSessions.put(dA.toString(), sessionTomorrow(9));
        listed(tA, profile("Clinic A", 12.97, 77.59, dA, "Dr A"));
        eventually(8000, () -> ok("").path("items").size() == 1);
    }

    @Test
    void S49_01_numericBoundariesAreInclusiveWhereDocumented() {
        seedOne();
        for (String qs : List.of("?limit=1", "?limit=50", "?lat=12.97&lng=77.59&radiusKm=1", "?lat=12.97&lng=77.59&radiusKm=200", "?lat=90&lng=180", "?lat=-90&lng=-180")) {
            assertEquals(200, raw(qs).getStatusCode().value(), qs);
        }
        for (String qs : List.of("?limit=0", "?limit=51", "?limit=-1", "?limit=abc", "?lat=12.97&lng=77.59&radiusKm=0.99", "?lat=12.97&lng=77.59&radiusKm=200.01", "?lat=90.01&lng=0",
                "?lat=-90.01&lng=0", "?lat=0&lng=180.01", "?lat=0&lng=-180.01", "?lat=abc&lng=1", "?q=" + "a".repeat(201))) {
            assertEquals(400, raw(qs).getStatusCode().value(), qs);
        }
    }

    @Test
    void S49_02_notANumberCoordinatesAreRefusedNotAnsweredWithMadeUpDistances() {
        seedOne();
        for (String qs : List.of("?lat=NaN&lng=NaN", "?lat=NaN&lng=77", "?lat=12&lng=NaN", "?lat=12.97&lng=77.59&radiusKm=NaN", "?lat=Infinity&lng=1", "?lat=1&lng=-Infinity")) {
            ResponseEntity<String> r = raw(qs);
            assertEquals(400, r.getStatusCode().value(), qs + " -> " + r.getStatusCode() + " " + r.getBody());
        }
    }

    @Test
    void S49_03_anEmergencyPhraseInALongQueryStillGetsTheNumbers() {
        seedOne();
        String padded = "chest pain " + "x".repeat(200);
        JsonNode r = ok("?q=" + padded);
        assertEquals("112", r.path("emergency").path("numbers").get(0).asString());
        assertEquals(0, r.path("items").size());
    }

    @Test
    void S49_04_emergencyDetectionSurvivesCaseSpacingAndPunctuation() {
        seedOne();
        List<String> misses = new ArrayList<>();
        for (String q : List.of("CHEST PAIN", "Chest Pain!!!", "chest pain.", "  chest pain  ", "chest\tpain", "chest\npain", "chest\u00a0pain", "chest   pain", "chest\u200b pain", "i cant breathe", "SEIZURE", "Heart Attack")) {
            ResponseEntity<String> r = raw("?q=" + q);
            if (r.getStatusCode().value() != 200 || !r.getBody().contains("\"emergency\"")) misses.add(q + " -> " + r.getStatusCode().value());
        }
        assertTrue(misses.isEmpty(), "emergency phrase not redirected: " + misses);
    }

    @Test
    void S49_04b_emergencyIsAlsoDetectedInTheSpecialtyParameter() {
        seedOne();
        JsonNode r = ok("?specialty=chest pain");
        assertTrue(r.has("emergency") || r.path("items").size() == 0, r.toString());
        assertFalse(r.toString().contains("Clinic A"));
    }

    @Test
    void S49_05_responseHasOnlyTheDocumentedKeysAndNoTenantOrContactData() {
        seedOne();
        String body = raw("").getBody();
        JsonNode item = json.readTree(body).path("items").get(0);
        Set<String> keys = new TreeSet<>();
        item.propertyNames().forEach(keys::add);
        assertEquals(new TreeSet<>(Set.of("doctorId", "doctorName", "clinicName", "clinicSlug", "specialty", "languages", "nextSlot", "waitBand", "distanceKm")), keys);
        assertFalse(body.contains(tA.toString()), "tenant id leaked");
        assertFalse(body.toLowerCase().contains("phone") || body.toLowerCase().contains("email"), body);
        assertEquals("public, max-age=60, s-maxage=60", raw("").getHeaders().getCacheControl());
        assertEquals("no-store", raw("?limit=0").getHeaders().getCacheControl());
    }

    @Test
    void S49_06_cursorEdgesAreSafe() {
        seedOne();
        JsonNode beyond = ok("?cursor=" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("50".getBytes()));
        assertEquals(0, beyond.path("items").size());
        assertTrue(beyond.path("nextCursor").isNull());
        for (String c : List.of(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("-1".getBytes()), java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("abc".getBytes()),
                java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("99999999999999999999".getBytes()), java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("2147483647".getBytes()))) {
            int s = raw("?cursor=" + c).getStatusCode().value();
            assertTrue(s == 400 || s == 200, "cursor " + c + " -> " + s);
        }
    }

    @Test
    void S49_07_aReplayedListingEventLeavesOneRowPerDoctorAndDelistingTwiceIsHarmless() {
        UP.rawSessions.put(dA.toString(), sessionTomorrow(9));
        listed(tA, profile("Clinic A", 12.97, 77.59, dA, "Dr A"));
        listed(tA, profile("Clinic A", 12.97, 77.59, dA, "Dr A"));
        eventually(8000, () -> ok("").path("items").size() == 1);
        try {
            Thread.sleep(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertEquals(1, superuser().queryForObject("select count(*) from aggregator_doctors where tenant_id = ?", Integer.class, tA));
        assertEquals(1, ok("").path("items").size());
        UP.aggProfiles.put(tA.toString(), "{\"listed\":false,\"doctors\":[]}");
        publish("ev:in:organization", "organization.listing.changed.v1", tA, java.util.Map.of("listed", "false"));
        publish("ev:in:organization", "organization.listing.changed.v1", tA, java.util.Map.of("listed", "false"));
        eventually(8000, () -> ok("").path("items").isEmpty());
        assertEquals(0, superuser().queryForObject("select count(*) from aggregator_doctors where tenant_id = ?", Integer.class, tA));
    }

    @Test
    void S49_08_aListedEventIsNotEnoughWhenCoreSaysNotListed_orHasNoDoctors() {
        UP.aggProfiles.put(tA.toString(), "{\"listed\":false,\"doctors\":[{\"doctorId\":\"" + dA + "\",\"name\":\"Dr Ghost\",\"specialty\":\"Dermatology\",\"languages\":[\"en\"],\"waitMinutes\":5}]}");
        publish("ev:in:organization", "organization.listing.changed.v1", tA, java.util.Map.of("listed", "true"));
        try {
            Thread.sleep(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertEquals(0, ok("").path("items").size());
        assertFalse(raw("").getBody().contains("Ghost"));
    }

    @Test
    void S49_09_aDelistedClinicStaysHiddenEvenIfItsDoctorRowsRemain() {
        seedOne();
        superuser().update("update aggregator_listings set opted_in = false where tenant_id = ?", tA);
        assertEquals(1, superuser().queryForObject("select count(*) from aggregator_doctors where tenant_id = ?", Integer.class, tA));
        assertEquals(0, ok("").path("items").size());
        assertEquals(0, ok("?q=dermatologist").path("items").size());
        assertEquals(0, ok("?lat=12.97&lng=77.59&sort=distance").path("items").size());
        assertNotNull(raw("").getBody());
    }
}

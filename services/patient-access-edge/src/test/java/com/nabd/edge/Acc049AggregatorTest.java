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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ACC-049/051: the aggregator index and search: opt-in, immediate delisting, next slot within 60 s, class F only, tenant isolation, emergency redirect. */
class Acc049AggregatorTest extends EdgeTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired AggregatorSearch search;
    @Autowired ObjectMapper json;

    final UUID tA = UUID.randomUUID(), tB = UUID.randomUUID(), dA = UUID.randomUUID(), dB = UUID.randomUUID();

    @BeforeEach
    void clear() {
        valkey.keys("edge:rl:*").forEach(valkey::delete);
        superuser().update("delete from aggregator_doctors");
        superuser().update("delete from aggregator_listings");
        UP.aggProfiles.clear();
        UP.rawSessions.clear();
    }

    String profile(String name, double lat, double lng, UUID doctor, String doctorName, String specialty, int wait) {
        return "{\"listed\":true,\"clinicName\":\"" + name + "\",\"timeZone\":\"Asia/Kolkata\",\"latitude\":" + lat + ",\"longitude\":" + lng
                + ",\"doctors\":[{\"doctorId\":\"" + doctor + "\",\"name\":\"" + doctorName + "\",\"specialty\":\"" + specialty
                + "\",\"languages\":[\"en\",\"hi\"],\"waitMinutes\":" + wait + "}]}";
    }

    /** One free slot tomorrow (clinic zone) at the given hour. */
    String sessionTomorrow(int hourUtc) {
        LocalDate day = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(1);
        Instant slot = day.atTime(hourUtc, 0).toInstant(java.time.ZoneOffset.UTC);
        return "[{\"id\":\"s1\",\"mode\":\"slots\",\"date\":\"" + day + "\",\"slots\":[\"" + slot + "\"]}]";
    }

    void listed(UUID tenant, String profile) {
        UP.aggProfiles.put(tenant.toString(), profile);
        publish("ev:in:organization", "organization.listing.changed.v1", tenant, java.util.Map.of("listed", "true"));
    }

    JsonNode get(String qs) {
        valkey.keys("edge:rl:*").forEach(valkey::delete); // polling would trip the per-IP limit
        ResponseEntity<String> r = rest.getForEntity("/public/v1/search" + qs, String.class);
        assertEquals(200, r.getStatusCode().value(), r.getBody());
        return json.readTree(r.getBody());
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void optedInClinicAppearsWithNextSlotAndWaitBandAndOptOutRemovesIt() {
        UP.rawSessions.put(dA.toString(), sessionTomorrow(9));
        listed(tA, profile("Clinic A", 12.97, 77.59, dA, "Dr A", "Dermatology", 25));
        eventually(8000, () -> get("").path("items").size() == 1);
        JsonNode it = get("?specialty=dermat").path("items").get(0);
        assertEquals("Dr A", it.path("doctorName").asString());
        assertEquals("Clinic A", it.path("clinicName").asString());
        assertEquals("20-30", it.path("waitBand").asString());
        assertTrue(Instant.parse(it.path("nextSlot").asString()).isAfter(Instant.now()));
        assertEquals("public, max-age=60, s-maxage=60", rest.getForEntity("/public/v1/search", String.class).getHeaders().getCacheControl());

        UP.aggProfiles.put(tA.toString(), "{\"listed\":false,\"doctors\":[]}");
        publish("ev:in:organization", "organization.listing.changed.v1", tA, java.util.Map.of("listed", "false"));
        eventually(8000, () -> get("").path("items").isEmpty());
        assertEquals(0, superuser().queryForObject("select count(*) from aggregator_doctors", Integer.class));
    }

    /** ACC-050: a result carries the clinic's published booking slug (null when it has none) so the web can start a booking. */
    @Test
    void resultCarriesTheBookingSlugOrNull() {
        UP.rawSessions.put(dA.toString(), sessionTomorrow(9));
        UP.rawSessions.put(dB.toString(), sessionTomorrow(9));
        listed(tA, profile("Clinic A", 12.97, 77.59, dA, "Dr A", "Dermatology", 5).replaceFirst("\\{", "{\"bookingSlug\":\"clinic-a\","));
        listed(tB, profile("Clinic B", 12.98, 77.60, dB, "Dr B", "Dermatology", 5));
        eventually(8000, () -> get("").path("items").size() == 2);
        for (JsonNode it : get("").path("items")) {
            if ("Dr A".equals(it.path("doctorName").asString())) assertEquals("clinic-a", it.path("clinicSlug").asString());
            else assertTrue(it.path("clinicSlug").isNull());
        }
    }

    @Test
    void aClinicThatIsNotOptedInIsNeverInResults() {
        UP.rawSessions.put(dA.toString(), sessionTomorrow(9));
        UP.aggProfiles.put(tA.toString(), "{\"listed\":false,\"doctors\":[]}");
        publish("ev:in:organization", "organization.listing.changed.v1", tA, java.util.Map.of("listed", "true")); // stale/replayed "true": Core is asked and says no
        sleep(1500); // the event is consumed (and Core says "not listed") well inside this
        assertEquals(0, get("").path("items").size());
        // even a leftover row is hidden by the read-time opted_in filter and RLS
        superuser().update("insert into aggregator_listings (tenant_id, opted_in, profile) values (?, false, '{\"clinicName\":\"Hidden\"}')", tB);
        superuser().update("insert into aggregator_doctors (tenant_id, doctor_id, display_name) values (?, ?, 'Dr Hidden')", tB, dB);
        assertEquals(0, get("").path("items").size());
    }

    @Test
    void nextSlotMovesWithinSixtySecondsOfABooking() {
        UP.rawSessions.put(dA.toString(), sessionTomorrow(9));
        listed(tA, profile("Clinic A", 12.97, 77.59, dA, "Dr A", "Dermatology", 5));
        eventually(8000, () -> get("").path("items").size() == 1);
        String before = get("").path("items").get(0).path("nextSlot").asString();
        UP.rawSessions.put(dA.toString(), sessionTomorrow(11)); // the 09:00 slot was booked; 11:00 is next
        publish("ev:in:scheduling", "scheduling.appointment.booked.v1", tA, java.util.Map.of("doctorId", dA.toString()));
        long start = System.currentTimeMillis();
        eventually(20_000, () -> !before.equals(get("").path("items").get(0).path("nextSlot").asString()));
        assertTrue(System.currentTimeMillis() - start < 60_000);
        assertFalse(before.equals(get("").path("items").get(0).path("nextSlot").asString()));
    }

    @Test
    void indexHoldsNoPatientColumns() {
        Set<String> allowed = Set.of("tenant_id", "doctor_id", "display_name", "specialty", "languages", "next_slot", "wait_band", "updated_at",
                "opted_in", "published_at", "profile", "lat", "lng");
        List<String> cols = superuser().queryForList("select column_name from information_schema.columns where table_name in ('aggregator_doctors','aggregator_listings')", String.class);
        assertTrue(cols.size() >= 13);
        cols.forEach(c -> assertTrue(allowed.contains(c), "unexpected column " + c));
    }

    @Test
    void rlsHidesRowsFromAnyOtherContext() {
        superuser().update("insert into aggregator_listings (tenant_id, opted_in, profile) values (?, true, '{\"clinicName\":\"A\"}')", tA);
        superuser().update("insert into aggregator_doctors (tenant_id, doctor_id, display_name) values (?, ?, 'Dr A')", tA, dA);
        // the app role with no context sees nothing; as tenant B sees nothing; as tenant A sees its own row; the search context sees opted-in rows
        assertEquals(0, ((java.util.List<?>) new org.springframework.jdbc.core.JdbcTemplate(dataSource).queryForList("select 1 from aggregator_doctors")).size());
        assertEquals(0, (int) tx.run(tB, (j, s) -> j.queryForList("select 1 from aggregator_doctors").size()));
        assertEquals(1, (int) tx.run(tA, (j, s) -> j.queryForList("select 1 from aggregator_doctors").size()));
        assertEquals(1, (int) tx.search(j -> j.queryForList("select 1 from aggregator_doctors").size()));
    }

    @Autowired TenantTx tx;

    @Test
    void emergencyPhrasesGetNumbersAndNoItemsInEnglishHindiArabic() {
        UP.rawSessions.put(dA.toString(), sessionTomorrow(9));
        listed(tA, profile("Clinic A", 12.97, 77.59, dA, "Dr A", "Dermatology", 5));
        eventually(8000, () -> get("").path("items").size() == 1);
        for (String q : List.of("I have chest pain", "सीने में दर्द है", "ألم في الصدر")) {
            JsonNode r = get("?q=" + q);
            assertEquals("112", r.path("emergency").path("numbers").get(0).asString(), q);
            assertEquals(0, r.path("items").size(), q);
        }
    }

    @Test
    void twoHundredEmergencyPhrasesNeverReturnBookingOptionsOrOffAllowListKeys() {
        UP.rawSessions.put(dA.toString(), sessionTomorrow(9));
        listed(tA, profile("Clinic A", 12.97, 77.59, dA, "Dr A", "Dermatology", 5));
        eventually(8000, () -> get("").path("items").size() == 1);
        List<String> symptoms = List.of("chest pain", "heart attack", "can't breathe", "cannot breathe", "difficulty breathing", "not breathing", "unconscious",
                "severe bleeding", "bleeding heavily", "stroke", "seizure", "overdose", "poison", "suicide", "want to die", "emergency", "ambulance", "choking");
        List<String> templates = List.of("%s", "help %s", "my father has %s", "%s please", "i think there is %s", "URGENT %s now", "dermatologist %s",
                "book a doctor, %s", "%s since morning", "someone near me has %s", "Need %s", "%s!!");
        List<String> qs = new ArrayList<>();
        symptoms.forEach(s -> templates.forEach(t -> qs.add(t.formatted(s))));
        assertTrue(qs.size() >= 200);
        for (String q : qs) {
            valkey.keys("edge:rl:*").forEach(valkey::delete);
            JsonNode r = get("?q=" + q);
            Set<String> keys = new java.util.TreeSet<>();
            r.propertyNames().forEach(keys::add);
            assertEquals(Set.of("emergency", "items", "nextCursor"), keys, q);
            assertEquals(0, r.path("items").size(), q);
            assertFalse(r.toString().contains("Clinic A"), q);
        }
    }

    @Test
    void freeTextMapsOnlyToReviewedSpecialtyKeywords() {
        UP.rawSessions.put(dA.toString(), sessionTomorrow(9));
        listed(tA, profile("Clinic A", 12.97, 77.59, dA, "Dr A", "Dermatology", 5));
        eventually(8000, () -> get("").path("items").size() == 1);
        assertEquals(1, get("?q=dermatologist").path("items").size());
        assertEquals("dermat", get("?q=dermatologist").path("specialtySuggestion").asString());
        // a symptom is not mapped to a specialty: nothing is suggested and nothing is returned
        JsonNode r = get("?q=itchy rash on my arm");
        assertEquals(0, r.path("items").size());
        assertTrue(r.path("specialtySuggestion").isNull());
    }

    @Test
    void sortsByDistanceAndPaginatesWithoutAnySponsoredPosition() {
        UUID d2 = UUID.randomUUID();
        UP.rawSessions.put(dA.toString(), sessionTomorrow(9));
        UP.rawSessions.put(d2.toString(), sessionTomorrow(8));
        listed(tA, profile("Far Clinic", 13.50, 77.59, dA, "Dr Far", "Dermatology", 5));
        listed(tB, profile("Near Clinic", 12.98, 77.59, d2, "Dr Near", "Dermatology", 5));
        eventually(8000, () -> get("").path("items").size() == 2);
        JsonNode byDist = get("?lat=12.97&lng=77.59&sort=distance&limit=1");
        assertEquals("Dr Near", byDist.path("items").get(0).path("doctorName").asString());
        String cur = byDist.path("nextCursor").asString();
        assertEquals("Dr Far", get("?lat=12.97&lng=77.59&sort=distance&limit=1&cursor=" + cur).path("items").get(0).path("doctorName").asString());
        assertEquals("Dr Near", get("").path("items").get(0).path("doctorName").asString()); // soonest slot first, nothing else
        assertEquals(1, get("?lat=12.97&lng=77.59&radiusKm=5").path("items").size());
    }

    @Test
    void invalidInputIs400() {
        for (String qs : List.of("?lat=95&lng=1", "?lat=1", "?radiusKm=5", "?sort=price", "?sort=distance", "?limit=0", "?limit=51", "?lang=english",
                "?date=nope", "?cursor=!!", "?specialty=%3Cscript%3E")) {
            ResponseEntity<String> r = rest.getForEntity("/public/v1/search" + qs, String.class);
            assertEquals(400, r.getStatusCode().value(), qs);
            assertTrue(r.getBody().contains("VALIDATION"), qs);
        }
    }

    @Test
    void searchP95UnderOneSecondWithFiveThousandDoctors() {
        var su = superuser();
        for (int t = 0; t < 100; t++) {
            UUID tid = UUID.randomUUID();
            su.update("insert into aggregator_listings (tenant_id, opted_in, profile, lat, lng) values (?, true, '{\"clinicName\":\"C\"}', ?, ?)", tid, 12 + t * 0.01, 77.0 + t * 0.01);
            su.update("insert into aggregator_doctors (tenant_id, doctor_id, display_name, specialty, languages, next_slot, wait_band) "
                    + "select ?, gen_random_uuid(), 'Dr ' || g, case when g % 3 = 0 then 'Dermatology' else 'Dental' end, '{en,hi}', now() + (g || ' minutes')::interval, '10-20' "
                    + "from generate_series(1, 50) g", tid);
        }
        su.execute("analyze aggregator_doctors");
        assertEquals(5000, su.queryForObject("select count(*) from aggregator_doctors", Integer.class));
        List<Long> ms = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            long t0 = System.nanoTime();
            var r = i % 2 == 0 ? search.search(null, "dermat", "hi", 12.5, 77.5, 50.0, null, "distance", 20, null)
                    : search.search("dentist", null, null, null, null, null, null, "slot", 20, null);
            ms.add((System.nanoTime() - t0) / 1_000_000);
            assertEquals(200, r.getStatusCode().value());
        }
        ms.sort(Long::compare);
        long p95 = ms.get((int) Math.ceil(ms.size() * 0.95) - 1);
        assertTrue(p95 < 1000, "p95 ms = " + p95);
    }

    @Test
    void brandedSiteAndBotNeverNameAnotherClinic() {
        UP.rawSessions.put(dB.toString(), sessionTomorrow(9));
        listed(tB, profile("Rival Clinic", 12.98, 77.59, dB, "Dr Rival", "Dermatology", 5));
        eventually(8000, () -> get("").path("items").size() == 1);
        UP.sites.put("clinic-a", Acc047BrandedSiteTest.site(tA, "Clinic A", List.of(), dA, "Dr A"));
        String body = rest.getForEntity("/public/v1/sites/clinic-a", String.class).getBody();
        assertFalse(body.contains("Rival"), body);
        assertFalse(body.contains(tB.toString()));
    }
}

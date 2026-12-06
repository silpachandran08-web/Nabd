package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ACC-054: the search log holds no identity, the daily rollup matches a 1,000-search fixture, and only Core's token reads the report. */
class Acc054DemandTest extends EdgeTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired DemandRollup rollup;
    @Autowired ObjectMapper json;

    static final String BLR = Geohash.encode5(12.97, 77.59), DEL = Geohash.encode5(28.61, 77.21);

    @BeforeEach
    void clear() {
        valkey.keys("edge:rl:*").forEach(valkey::delete);
        superuser().update("delete from search_events");
        superuser().update("delete from demand_rollup");
        superuser().update("delete from aggregator_doctors");
        superuser().update("delete from aggregator_listings");
    }

    void clinic(double lat, double lng, String specialty, boolean optedIn) {
        UUID t = UUID.randomUUID();
        superuser().update("insert into aggregator_listings (tenant_id, opted_in, lat, lng) values (?, ?, ?, ?)", t, optedIn, lat, lng);
        superuser().update("insert into aggregator_doctors (tenant_id, doctor_id, display_name, specialty) values (?, ?, 'Dr X', ?)", t, UUID.randomUUID(), specialty);
    }

    void events(LocalDate day, int n, int unmatched, String specialty, String area) {
        Timestamp at = Timestamp.from(day.atTime(10, 0).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant());
        for (int i = 0; i < n; i++) {
            superuser().update("insert into search_events (at, specialty, lang, geohash5, results, channel) values (?, ?, 'en', ?, ?, 'web')",
                    at, specialty, area, i < unmatched ? 0 : 3);
        }
    }

    @Test
    void geohashMatchesTheReferenceCell() {
        assertEquals("ezs42", Geohash.encode5(42.6, -5.6)); // the geohash.org reference example
    }

    @Test
    void dailyRollupMatchesAThousandSyntheticSearches() {
        LocalDate day = rollup.today().minusDays(1);
        clinic(12.97, 77.59, "Dermatology", true);
        clinic(12.971, 77.591, "Skin and Dermatology", true);
        clinic(12.97, 77.59, "Dentistry", true);
        clinic(12.97, 77.59, "Dermatology", false); // delisted: not coverage
        events(day, 600, 100, "dermat", BLR);
        events(day, 300, 300, "dent", DEL);
        events(day, 100, 0, null, null);

        assertEquals(4, rollup.rollup(day)); // the fourth row is coverage with no demand: dentistry in the Bengaluru cell
        List<Map<String, Object>> rows = rollup.report(day, day);
        Map<String, Object> derm = rows.stream().filter(r -> r.get("specialty").equals("dermat")).findFirst().orElseThrow();
        assertEquals(BLR, derm.get("area"));
        assertEquals(600L, derm.get("searches"));
        assertEquals(100L, derm.get("unmatched"));
        assertEquals(2L, derm.get("listedClinics"));
        Map<String, Object> dent = rows.stream().filter(r -> r.get("specialty").equals("dent") && r.get("area").equals(DEL)).findFirst().orElseThrow();
        assertEquals(DEL, dent.get("area"));
        assertEquals(300L, dent.get("unmatched"));
        assertEquals(0L, dent.get("listedClinics")); // demand with no clinic: where to recruit
        Map<String, Object> none = rows.stream().filter(r -> r.get("area").equals("none")).findFirst().orElseThrow();
        assertEquals(100L, none.get("searches"));
        assertEquals(1L, rows.stream().filter(r -> r.get("specialty").equals("dent") && r.get("area").equals(BLR)).findFirst().orElseThrow().get("listedClinics"));
        assertEquals(1000L, rows.stream().mapToLong(r -> (Long) r.get("searches")).sum());
        assertEquals(dent.get("unmatched"), rows.get(0).get("unmatched")); // busiest unmatched first
        rollup.rollup(day); // idempotent
        assertEquals(4, superuser().queryForObject("select count(*) from demand_rollup", Integer.class));
    }

    @Test
    void aSearchIsLoggedWithoutIdentityAndPagingDoesNotCountTwice() {
        clinic(12.97, 77.59, "Dermatology", true);
        ResponseEntity<String> r = rest.exchange("/public/v1/search?specialty=dermatology&lang=en&lat=12.9716&lng=77.5946&q=my+phone+is+9800000000",
                HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), String.class);
        assertEquals(200, r.getStatusCode().value(), r.getBody());
        valkey.keys("edge:rl:*").forEach(valkey::delete);
        rest.getForEntity("/public/v1/search?specialty=nothingmatches&lat=12.9716&lng=77.5946", String.class);
        valkey.keys("edge:rl:*").forEach(valkey::delete);
        rest.getForEntity("/public/v1/search?specialty=dermatology&cursor=MQ", String.class); // page 2: not logged

        List<Map<String, Object>> ev = superuser().queryForList("select * from search_events order by id");
        assertEquals(2, ev.size());
        assertEquals("dermat", ev.get(0).get("specialty"));
        assertEquals(BLR, ev.get(0).get("geohash5"));
        assertEquals("en", ev.get(0).get("lang"));
        assertEquals(0, ev.get(1).get("results"));
        // the table has no column that could hold a phone, name, IP, free text or precise position
        List<String> cols = superuser().queryForList("select column_name from information_schema.columns where table_name = 'search_events'", String.class);
        assertEquals(java.util.Set.of("id", "at", "specialty", "lang", "geohash5", "results", "channel"), new java.util.HashSet<>(cols));
        assertFalse(ev.toString().contains("9800000000"));
        assertFalse(ev.toString().contains("12.97"));
    }

    @Test
    void anEmergencyPhraseIsNeverLogged() {
        rest.getForEntity("/public/v1/search?q=ambulance", String.class);
        assertEquals(0, superuser().queryForObject("select count(*) from search_events", Integer.class));
    }

    @Test
    void onlyCoreTokenReadsTheReport() {
        LocalDate day = rollup.today().minusDays(1);
        events(day, 5, 2, "dent", DEL);
        rollup.rollup(day);
        assertEquals(401, rest.getForEntity("/internal/v1/aggregator/demand", String.class).getStatusCode().value());
        HttpHeaders bad = new HttpHeaders();
        bad.setBearerAuth("wrong");
        assertEquals(401, rest.exchange("/internal/v1/aggregator/demand", HttpMethod.GET, new HttpEntity<>(bad), String.class).getStatusCode().value());
        HttpHeaders ok = new HttpHeaders();
        ok.setBearerAuth("test-demand-token");
        ResponseEntity<String> r = rest.exchange("/internal/v1/aggregator/demand", HttpMethod.GET, new HttpEntity<>(ok), String.class);
        assertEquals(200, r.getStatusCode().value(), r.getBody());
        JsonNode rows = json.readTree(r.getBody()).path("rows");
        assertEquals(1, rows.size());
        assertEquals(5, rows.get(0).path("searches").asInt());
        assertEquals(2, rows.get(0).path("unmatched").asInt());
        assertEquals(400, rest.exchange("/internal/v1/aggregator/demand?from=x", HttpMethod.GET, new HttpEntity<>(ok), String.class).getStatusCode().value());
        assertTrue(r.getHeaders().getCacheControl().contains("no-store"));
    }
}

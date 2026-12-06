package com.nabd.edge;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * ACC-049/051: GET /public/v1/search. Opted-in doctors with next slot and wait band, class F only. Order is the caller's sort key and nothing else:
 * no sponsored position, no per-clinic boost (no competitor promotion). An emergency phrase never searches: it answers with the local numbers.
 * The cache is 60 s, which also bounds how long a CDN can show a clinic that just delisted (shortcut: no purge call).
 */
@RestController
class AggregatorSearch {

    private static final Pattern LANG = Pattern.compile("^[a-z]{2,3}$");
    private static final Pattern WORD = Pattern.compile("^[\\p{L}\\p{N} .'-]{1,40}$");
    private static final String PUBLIC_CACHE = "public, max-age=60, s-maxage=60";

    private final TenantTx tx;
    private final EdgeProperties props;
    private final DemandRollup demand;

    AggregatorSearch(TenantTx tx, EdgeProperties props, DemandRollup demand) {
        this.tx = tx;
        this.props = props;
        this.demand = demand;
    }

    @GetMapping("/public/v1/search")
    ResponseEntity<?> search(@RequestParam(required = false) String q, @RequestParam(required = false) String specialty, @RequestParam(required = false) String lang,
                             @RequestParam(required = false) Double lat, @RequestParam(required = false) Double lng, @RequestParam(required = false) Double radiusKm,
                             @RequestParam(required = false) String date, @RequestParam(defaultValue = "slot") String sort,
                             @RequestParam(defaultValue = "20") int limit, @RequestParam(required = false) String cursor) {
        if (EmergencyDetector.isEmergency(q)) { // before the length check: a long message that contains an emergency still gets the numbers
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("emergency", Map.of("numbers", EmergencyDetector.numbers(props.region())));
            e.put("items", List.of());
            e.put("nextCursor", null);
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(e);
        }
        if (q != null && q.length() > 200) return bad("q");
        if (specialty != null && !WORD.matcher(specialty).matches()) return bad("specialty");
        if (lang != null && !LANG.matcher(lang).matches()) return bad("lang");
        if ((lat == null) != (lng == null) || lat != null && (!Double.isFinite(lat) || !Double.isFinite(lng)) || lat != null && (lat < -90 || lat > 90 || lng < -180 || lng > 180)) return bad("lat");
        if (radiusKm != null && (lat == null || !Double.isFinite(radiusKm) || radiusKm < 1 || radiusKm > 200)) return bad("radiusKm");
        if (!sort.equals("slot") && !sort.equals("distance") || sort.equals("distance") && lat == null) return bad("sort");
        if (limit < 1 || limit > 50) return bad("limit");
        Timestamp from = null;
        if (date != null) {
            try {
                from = Timestamp.from(LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toInstant());
            } catch (DateTimeParseException e) {
                return bad("date");
            }
        }
        int offset = 0;
        if (cursor != null) {
            try {
                offset = Integer.parseInt(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                return bad("cursor");
            }
            if (offset < 0) return bad("cursor");
        }
        String stem = specialty != null ? specialty.toLowerCase(java.util.Locale.ROOT) : SpecialtyKeywords.stem(q);
        boolean unmapped = specialty == null && q != null && !q.isBlank() && stem == null;

        List<Object> args = new ArrayList<>();
        String dist = lat == null ? "null::float8" : "(6371 * 2 * asin(sqrt(least(1, power(sin(radians((l.lat - ?) / 2)), 2) + cos(radians(?)) * cos(radians(l.lat)) * power(sin(radians((l.lng - ?) / 2)), 2)))))";
        if (lat != null) {
            args.add(lat);
            args.add(lat);
            args.add(lng);
        }
        StringBuilder where = new StringBuilder("l.opted_in");
        if (stem != null) {
            where.append(" and lower(d.specialty) like ?");
            args.add("%" + stem.replace("%", "").replace("_", "") + "%");
        }
        if (lang != null) {
            where.append(" and ? = any(d.languages)");
            args.add(lang);
        }
        if (from != null) {
            where.append(" and d.next_slot >= ?");
            args.add(from);
        }
        if (lat != null) {
            where.append(" and l.lat is not null and l.lng is not null");
        }
        String inner = "select d.doctor_id, d.display_name, d.specialty, d.languages, d.next_slot, d.wait_band, l.profile->>'clinicName' clinic_name, nullif(l.profile->>'bookingSlug', '') booking_slug, "
                + dist + " as dist from aggregator_doctors d join aggregator_listings l on l.tenant_id = d.tenant_id where " + where;
        String sql = "select * from (" + inner + ") x" + (radiusKm != null ? " where dist <= ?" : "") + " order by "
                + (sort.equals("distance") ? "dist asc nulls last, next_slot asc nulls last" : "next_slot asc nulls last, dist asc nulls last")
                + ", doctor_id limit ? offset ?";
        if (radiusKm != null) args.add(radiusKm);
        args.add(limit + 1);
        args.add(offset);
        // ACC-054: the first page of a valid search is logged without identity (stem, language, geohash-5, result count); never q or the position
        String logged = specialty != null ? specialty : stem;
        if (unmapped) {
            if (offset == 0) demand.log(null, lang, lat, lng, 0);
            return ok(List.of(), null, null);
        }
        List<Map<String, Object>> rows = tx.search(jdbc -> jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("doctorId", rs.getString("doctor_id"));
            m.put("doctorName", rs.getString("display_name"));
            m.put("clinicName", rs.getString("clinic_name"));
            m.put("clinicSlug", rs.getString("booking_slug")); // ACC-050: null = no online booking page, the web shows no Book button
            m.put("specialty", rs.getString("specialty"));
            m.put("languages", List.of((String[]) rs.getArray("languages").getArray()));
            Timestamp ns = rs.getTimestamp("next_slot");
            m.put("nextSlot", ns == null ? null : ns.toInstant().toString());
            m.put("waitBand", rs.getString("wait_band"));
            double dk = rs.getDouble("dist");
            m.put("distanceKm", rs.wasNull() ? null : Math.round(dk * 10) / 10.0);
            return m;
        }, args.toArray()));
        if (offset == 0) demand.log(logged, lang, lat, lng, rows.size());
        String next = null;
        if (rows.size() > limit) {
            rows = rows.subList(0, limit);
            next = Base64.getUrlEncoder().withoutPadding().encodeToString(String.valueOf(offset + limit).getBytes(StandardCharsets.UTF_8));
        }
        return ok(rows, next, stem);
    }

    private static ResponseEntity<Map<String, Object>> ok(List<Map<String, Object>> items, String next, String suggestion) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("nextCursor", next);
        m.put("specialtySuggestion", suggestion);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PUBLIC_CACHE).body(m);
    }

    private static ResponseEntity<Map<String, Object>> bad(String field) {
        return ResponseEntity.status(400).header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of("status", 400, "code", "VALIDATION", "field", field));
    }
}

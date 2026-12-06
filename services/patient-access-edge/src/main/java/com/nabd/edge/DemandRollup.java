package com.nabd.edge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * ACC-054: the daily demand-vs-coverage rollup and the search log behind it. Search events hold no identity (see V110); the rollup keeps counts per
 * clinic-zone day x geohash-5 area x specialty key, next to the number of opted-in clinics covering that area and specialty when it ran.
 * A sweep every 15 minutes builds yesterday's rows if they are missing (so a restart or a late start never skips a day) and deletes events past 400 days.
 */
@Component
public class DemandRollup {

    private static final Logger log = LoggerFactory.getLogger(DemandRollup.class);
    private static final Map<String, String> ZONES = Map.of("in", "Asia/Kolkata", "sa", "Asia/Riyadh", "ae", "Asia/Dubai", "qa", "Asia/Qatar");

    private final JdbcTemplate jdbc;
    private final TenantTx tenantTx;
    private final TransactionTemplate tx;
    private final ZoneId zone;

    DemandRollup(JdbcTemplate jdbc, TenantTx tenantTx, TransactionTemplate tx, EdgeProperties props) {
        this.jdbc = jdbc;
        this.tenantTx = tenantTx;
        this.tx = tx;
        this.zone = ZoneId.of(ZONES.getOrDefault(props.region().toLowerCase(java.util.Locale.ROOT), "Asia/Kolkata"));
    }

    LocalDate today() {
        return LocalDate.now(zone);
    }

    /** Never throws: a failed log line must not fail a patient's search. Only class F values arrive here. */
    void log(String specialty, String lang, Double lat, Double lng, int results) {
        try {
            String area = lat == null || lng == null ? null : Geohash.encode5(lat, lng);
            jdbc.update("insert into search_events (specialty, lang, geohash5, results, channel) values (?, ?, ?, ?, 'web')",
                    specialty == null ? null : SpecialtyKeywords.key(specialty), lang, area, results);
        } catch (RuntimeException e) {
            log.warn("search event not stored: {}", e.getClass().getSimpleName()); // log-phi-ok: exception class name only
        }
    }

    @Scheduled(fixedDelay = 900_000, initialDelay = 60_000)
    public void sweep() {
        try {
            LocalDate yesterday = today().minusDays(1);
            Integer have = jdbc.queryForObject("select count(*) from demand_rollup where day = ?", Integer.class, yesterday);
            if (have != null && have == 0) {
                rollup(yesterday);
            }
            jdbc.update("delete from search_events where at < now() - interval '400 days'");
            jdbc.update("delete from demand_rollup where day < current_date - 400");
        } catch (RuntimeException e) {
            log.warn("demand rollup sweep failed: {}", e.getClass().getSimpleName()); // log-phi-ok: exception class name only
        }
    }

    /** Rebuilds one day (idempotent): demand from that clinic-zone day's events, coverage from the listings as they are now. Returns the row count. */
    public int rollup(LocalDate day) {
        Timestamp from = Timestamp.from(day.atStartOfDay(zone).toInstant());
        Timestamp to = Timestamp.from(day.plusDays(1).atStartOfDay(zone).toInstant());
        Map<String, int[]> rows = new LinkedHashMap<>(); // "area|specialty" -> {searches, unmatched, listed}
        jdbc.query("select coalesce(geohash5, 'none') a, coalesce(specialty, 'any') s, count(*) n, count(*) filter (where results = 0) u"
                + " from search_events where at >= ? and at < ? group by 1, 2", rs -> {
            rows.put(rs.getString("a") + "|" + rs.getString("s"), new int[]{rs.getInt("n"), rs.getInt("u"), 0});
        }, from, to);

        Map<String, Set<UUID>> clinics = new HashMap<>();
        tenantTx.search(j -> {
            j.query("select l.tenant_id, l.lat, l.lng, d.specialty from aggregator_listings l join aggregator_doctors d on d.tenant_id = l.tenant_id"
                    + " where l.opted_in and l.lat is not null and l.lng is not null", rs -> {
                String key = Geohash.encode5(rs.getDouble("lat"), rs.getDouble("lng")) + "|" + SpecialtyKeywords.key(rs.getString("specialty"));
                clinics.computeIfAbsent(key, k -> new HashSet<>()).add(UUID.fromString(rs.getString("tenant_id")));
            });
            return null;
        });
        clinics.forEach((k, set) -> rows.computeIfAbsent(k, x -> new int[]{0, 0, 0})[2] = set.size());
        // searches that named no specialty ("any") are covered by every clinic in the area
        Map<String, Set<UUID>> perArea = new HashMap<>();
        clinics.forEach((k, set) -> perArea.computeIfAbsent(k.substring(0, 5), a -> new HashSet<>()).addAll(set));
        rows.forEach((k, v) -> {
            if (k.endsWith("|any") && !k.startsWith("none")) {
                v[2] = perArea.getOrDefault(k.substring(0, 5), Set.of()).size();
            }
        });

        tx.executeWithoutResult(s -> {
            jdbc.update("delete from demand_rollup where day = ?", day);
            rows.forEach((k, v) -> {
                String[] p = k.split("\\|", 2);
                jdbc.update("insert into demand_rollup (day, area, specialty, searches, unmatched, listed_clinics) values (?, ?, ?, ?, ?, ?)", day, p[0], p[1], v[0], v[1], v[2]);
            });
        });
        return rows.size();
    }

    /** The report: rows summed over [from, to]; listedClinics is the largest daily value (coverage is a snapshot, not a flow). Busiest unmatched first. */
    List<Map<String, Object>> report(LocalDate from, LocalDate to) {
        return jdbc.query("select area, specialty, sum(searches) s, sum(unmatched) u, max(listed_clinics) c from demand_rollup where day between ? and ?"
                + " group by area, specialty order by u desc, s desc, area, specialty limit 500", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("area", rs.getString("area"));
            m.put("specialty", rs.getString("specialty"));
            m.put("searches", rs.getLong("s"));
            m.put("unmatched", rs.getLong("u"));
            m.put("listedClinics", rs.getLong("c"));
            return m;
        }, from, to);
    }
}

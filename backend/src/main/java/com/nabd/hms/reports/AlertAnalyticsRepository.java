package com.nabd.hms.reports;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-034: the alert rollups (V5092). refreshDay is the projector (one clinic day, idempotent upsert, callers run in the
 * clinic's scope); the readers use only the rollups. The cross-tenant readers call the SECURITY DEFINER functions that return
 * sums per rule and never a clinic's own row. No patient data anywhere: rule ids and reason codes only.
 */
@Repository
class AlertAnalyticsRepository {

    @io.swagger.v3.oas.annotations.media.Schema(name = "AlertAnalyticsRule")
    record Rule(String ruleId, String kind, String severity, String tier, long shown, long overridden, long removed, long tenants,
                Map<String, Long> reasons) {
    }

    /** kind, severity and tier counts for the simulation. */
    record Base(String kind, String severity, String tier, long shown, long overridden, long removed) {
    }

    private static final TypeReference<Map<String, Long>> REASONS = new TypeReference<>() {
    };

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    AlertAnalyticsRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** [start, end) is the clinic day. Recomputed from the events, so a late decision is picked up by the next run. */
    void refreshDay(UUID tenantId, LocalDate day, Instant start, Instant end) {
        Timestamp s = Timestamp.from(start);
        Timestamp e = Timestamp.from(end);
        jdbc.update("""
                INSERT INTO alert_rollups_daily (tenant_id, day, rule_id, kind, severity, tier, shown, overridden, removed, reasons)
                SELECT ?, ?, e.rule_id, min(e.kind), min(e.severity), (array_agg(e.tier ORDER BY e.shown_at DESC))[1], count(*),
                       count(*) FILTER (WHERE e.decision = 'overridden'), count(*) FILTER (WHERE e.decision = 'line_removed'),
                       COALESCE((SELECT jsonb_object_agg(r.reason_code, r.n) FROM (
                                   SELECT x.reason_code, count(*) AS n FROM rx_alert_events x
                                    WHERE x.tenant_id = ? AND x.rule_id = e.rule_id AND x.shown_at >= ? AND x.shown_at < ?
                                      AND x.decision = 'overridden' AND x.reason_code IS NOT NULL GROUP BY x.reason_code) r), '{}'::jsonb)
                  FROM rx_alert_events e WHERE e.tenant_id = ? AND e.shown_at >= ? AND e.shown_at < ? GROUP BY e.rule_id
                ON CONFLICT (tenant_id, day, rule_id) DO UPDATE SET kind = EXCLUDED.kind, severity = EXCLUDED.severity, tier = EXCLUDED.tier,
                  shown = EXCLUDED.shown, overridden = EXCLUDED.overridden, removed = EXCLUDED.removed, reasons = EXCLUDED.reasons, updated_at = now()
                """, tenantId, Date.valueOf(day), tenantId, s, e, tenantId, s, e);
        jdbc.update("""
                INSERT INTO alert_rx_daily (tenant_id, day, rx_count)
                SELECT ?, ?, count(*) FROM prescriptions WHERE tenant_id = ? AND status = 'signed' AND signed_at >= ? AND signed_at < ?
                ON CONFLICT (tenant_id, day) DO UPDATE SET rx_count = EXCLUDED.rx_count, updated_at = now()
                """, tenantId, Date.valueOf(day), tenantId, s, e);
    }

    boolean projected(UUID tenantId, LocalDate day) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM alert_rx_daily WHERE tenant_id = ? AND day = ?)",
                Boolean.class, tenantId, Date.valueOf(day)));
    }

    /** The clinic's own rollups (RLS binds the tenant), grouped by rule or by kind. */
    List<Rule> tenantRules(UUID tenantId, LocalDate from, LocalDate to, boolean byKind) {
        String key = byKind ? "kind" : "rule_id";
        return jdbc.query("SELECT " + key + " AS k, min(kind) AS kind, min(severity) AS severity, min(tier) AS tier, sum(shown) AS shown, "
                        + "sum(overridden) AS overridden, sum(removed) AS removed FROM alert_rollups_daily "
                        + "WHERE tenant_id = ? AND day BETWEEN ? AND ? GROUP BY " + key + " ORDER BY sum(shown) DESC, " + key,
                (rs, i) -> new Rule(rs.getString("k"), rs.getString("kind"), rs.getString("severity"), rs.getString("tier"),
                        rs.getLong("shown"), rs.getLong("overridden"), rs.getLong("removed"), 1, tenantReasons(tenantId, from, to, rs.getString("k"), byKind)),
                tenantId, Date.valueOf(from), Date.valueOf(to));
    }

    private Map<String, Long> tenantReasons(UUID tenantId, LocalDate from, LocalDate to, String k, boolean byKind) {
        Map<String, Long> out = new java.util.TreeMap<>();
        jdbc.query("SELECT j.key AS reason, sum(j.value::int) AS n FROM alert_rollups_daily a, jsonb_each_text(a.reasons) j "
                        + "WHERE a.tenant_id = ? AND a." + (byKind ? "kind" : "rule_id") + " = ? AND a.day BETWEEN ? AND ? GROUP BY j.key",
                rs -> {
                    out.put(rs.getString("reason"), rs.getLong("n"));
                }, tenantId, k, Date.valueOf(from), Date.valueOf(to));
        return out;
    }

    long tenantInterruptive(UUID tenantId, LocalDate from, LocalDate to) {
        Long n = jdbc.queryForObject("SELECT COALESCE(sum(shown), 0) FROM alert_rollups_daily WHERE tenant_id = ? AND tier = 'interruptive' AND day BETWEEN ? AND ?",
                Long.class, tenantId, Date.valueOf(from), Date.valueOf(to));
        return n == null ? 0 : n;
    }

    long tenantRx(UUID tenantId, LocalDate from, LocalDate to) {
        Long n = jdbc.queryForObject("SELECT COALESCE(sum(rx_count), 0) FROM alert_rx_daily WHERE tenant_id = ? AND day BETWEEN ? AND ?",
                Long.class, tenantId, Date.valueOf(from), Date.valueOf(to));
        return n == null ? 0 : n;
    }

    List<Rule> csoRules(LocalDate from, LocalDate to) {
        return jdbc.query("SELECT * FROM cds_alert_rollup_rules(?, ?) ORDER BY shown DESC, rule_id",
                (rs, i) -> new Rule(rs.getString("rule_id"), rs.getString("kind"), rs.getString("severity"), rs.getString("tier"),
                        rs.getLong("shown"), rs.getLong("overridden"), rs.getLong("removed"), rs.getLong("tenants"), reasons(rs.getString("reasons"))),
                Date.valueOf(from), Date.valueOf(to));
    }

    List<Base> csoBase(LocalDate from, LocalDate to) {
        return jdbc.query("SELECT * FROM cds_alert_rollup_base(?, ?)",
                (rs, i) -> new Base(rs.getString("kind"), rs.getString("severity"), rs.getString("tier"), rs.getLong("shown"),
                        rs.getLong("overridden"), rs.getLong("removed")), Date.valueOf(from), Date.valueOf(to));
    }

    long csoRx(LocalDate from, LocalDate to) {
        Long n = jdbc.queryForObject("SELECT cds_alert_rx_total(?, ?)", Long.class, Date.valueOf(from), Date.valueOf(to));
        return n == null ? 0 : n;
    }

    /** The clinical-safety floor of a (kind, severity), from the same SQL function the tier switch enforces (V3880). */
    String floor(String kind, String severity) {
        return jdbc.queryForObject("SELECT alert_tier_floor(?, ?)", String.class, kind, severity);
    }

    private Map<String, Long> reasons(String json) {
        return json == null ? Map.of() : mapper.readValue(json, REASONS);
    }
}

package com.nabd.hms.specialty;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.specialty.GrowthMath.Lms;
import com.nabd.hms.specialty.api.GrowthAlertLink;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CLN-053: a child's growth on the WHO LMS reference. Z-scores and percentiles are computed here from growth_reference_lms (never in the UI);
 * where the reference holds no row for the child's sex/age/length the point carries null z and percentile (no value is invented). Faltering
 * rules (z below -2, or a drop across two major percentile lines, on weight-for-age, length/height-for-age or weight-for-length) put the child on the
 * growth-watch list when vitals are saved.
 */
@Service
public class GrowthService implements GrowthAlertLink {

    /** WHO 2006 covers birth to 5 years (1826 days); WHO 2007 covers the years after. Which standard India uses from 5 (WHO 2007 or IAP 2015) is a pending decision. */
    static final int WHO2006_MAX_DAYS = 1826;
    /** Reference rows further apart than this are not interpolated (a sparse import must not produce a z-score). */
    private static final int MAX_AGE_GAP_DAYS = 62;
    private static final double MAX_LENGTH_GAP_CM = 1.0;
    private static final int MAX_POINTS = 200;
    private static final int MAX_CURVE_ROWS = 300;
    private static final int CHILD_MAX_YEARS = 19;
    static final Set<String> CHARTS = Set.of("wfa", "lhfa", "wfl", "bmi", "hcfa");
    private static final List<String> FALTERING_CHARTS = List.of("wfa", "lhfa", "wfl");

    public record Point(Instant at, int ageDays, double value, Double z, Double percentile) {
    }

    public record CurvePoint(double x, double value) {
    }

    public record Alert(String indicator, String rule, Instant at, Double z) {
    }

    public record Growth(String chart, String sex, List<Point> points, Map<String, List<CurvePoint>> referenceCurves, List<Alert> alerts, boolean onGrowthWatch) {
    }

    public record WatchEntry(UUID patientId, String indicator, String reason, Instant addedAt) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenant;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final PatientRefs refs;

    GrowthService(JdbcTemplate jdbc, TenantContext tenant, ClinicClock clock, AuditService audit, ActorDirectory actors, EventPublisher events, PatientRefs refs) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.refs = refs;
    }

    private record Child(LocalDate dob, String sex) {
    }

    private Child child(UUID patientId) {
        return jdbc.query("SELECT dob, gender FROM patients WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Child(rs.getObject("dob", LocalDate.class), rs.getString("gender")), tenant.current(), patientId).stream().findFirst()
                .orElseThrow(ApiException::notFound);
    }

    private record Vit(Instant at, Double weightKg, Double heightCm, Double headCm) {
    }

    private List<Vit> vitals(UUID patientId) {
        List<Vit> rows = jdbc.query("SELECT recorded_at, weight_kg, height_cm, head_circumference_cm FROM vitals WHERE tenant_id = ? AND patient_id = ? " +
                        "ORDER BY recorded_at DESC LIMIT ?",
                (rs, i) -> new Vit(rs.getTimestamp("recorded_at").toInstant(), num(rs.getBigDecimal("weight_kg")), num(rs.getBigDecimal("height_cm")),
                        num(rs.getBigDecimal("head_circumference_cm"))), tenant.current(), patientId, MAX_POINTS);
        List<Vit> asc = new ArrayList<>(rows);
        java.util.Collections.reverse(asc);
        return asc;
    }

    private static Double num(BigDecimal v) {
        return v == null ? null : v.doubleValue();
    }

    @Transactional(readOnly = true)
    public Growth growth(UUID patientId, String chart) {
        if (!CHARTS.contains(chart)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "unknown-chart", "Unknown chart", "chart must be one of wfa, lhfa, wfl, bmi, hcfa.");
        }
        Child c = child(patientId);
        List<Point> points = points(c, chart, vitals(patientId));
        boolean onWatch = !jdbc.queryForList("SELECT 1 FROM growth_watch WHERE tenant_id = ? AND patient_id = ? AND cleared_at IS NULL", tenant.current(), patientId).isEmpty();
        return new Growth(chart, c.sex(), points, curves(c, chart, points), alerts(chart, points), onWatch);
    }

    private List<Point> points(Child c, String chart, List<Vit> vitals) {
        UUID t = tenant.current();
        List<Point> out = new ArrayList<>();
        for (Vit v : vitals) {
            int age = (int) ChronoUnit.DAYS.between(c.dob(), clock.clinicDate(t, v.at()));
            if (age < 0) continue;
            Double x = switch (chart) {
                case "wfa", "wfl" -> v.weightKg();
                case "lhfa" -> v.heightCm();
                case "hcfa" -> v.headCm();
                default -> v.weightKg() == null || v.heightCm() == null ? null : v.weightKg() / Math.pow(v.heightCm() / 100, 2);
            };
            if (x == null) continue;
            Lms r = "male".equals(c.sex()) || "female".equals(c.sex()) ? lookup(chart, c.sex(), age, v.heightCm()) : null;
            Double z = r == null ? null : round2(GrowthMath.zScore(x, r));
            Double pct = r == null ? null : round2(GrowthMath.percentile(GrowthMath.zScore(x, r)));
            out.add(new Point(v.at(), age, "bmi".equals(chart) ? round2(x) : x, z, pct));
        }
        return out;
    }

    private static double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /** The LMS row for this child, interpolated between the two reference rows that bracket the age (or length for weight-for-length); null if outside the table. */
    private Lms lookup(String chart, String sex, int ageDays, Double lengthCm) {
        boolean byLength = "wfl".equals(chart);
        if (byLength && (lengthCm == null || ageDays >= WHO2006_MAX_DAYS)) return null;
        String standard = ageDays < WHO2006_MAX_DAYS ? "WHO2006" : "WHO2007";
        String col = byLength ? "length_cm" : "age_days";
        double key = byLength ? BigDecimal.valueOf(lengthCm).setScale(1, RoundingMode.HALF_UP).doubleValue() : ageDays;
        double maxGap = byLength ? MAX_LENGTH_GAP_CM : MAX_AGE_GAP_DAYS;
        String sql = "SELECT l, m, s, " + col + " AS k FROM growth_reference_lms WHERE standard = ? AND indicator = ? AND sex = ? AND " + col;
        Object[] a = {standard, chart, sex, byLength ? BigDecimal.valueOf(key) : (Object) ageDays};
        var mapper = (org.springframework.jdbc.core.RowMapper<double[]>) (rs, i) -> new double[]{rs.getDouble("l"), rs.getDouble("m"), rs.getDouble("s"), rs.getDouble("k")};
        double[] lo = jdbc.query(sql + " <= ? ORDER BY " + col + " DESC LIMIT 1", mapper, a).stream().findFirst().orElse(null);
        double[] hi = jdbc.query(sql + " >= ? ORDER BY " + col + " ASC LIMIT 1", mapper, a).stream().findFirst().orElse(null);
        if (lo == null || hi == null) return null;
        Lms l0 = new Lms(lo[0], lo[1], lo[2]);
        if (hi[3] == lo[3]) return l0;
        if (hi[3] - lo[3] > maxGap) return null;
        return l0.lerp(new Lms(hi[0], hi[1], hi[2]), (key - lo[3]) / (hi[3] - lo[3]));
    }

    private Map<String, List<CurvePoint>> curves(Child c, String chart, List<Point> points) {
        Map<String, List<CurvePoint>> out = new LinkedHashMap<>();
        for (String k : new String[]{"p3", "p15", "p50", "p85", "p97"}) out.put(k, new ArrayList<>());
        if (!("male".equals(c.sex()) || "female".equals(c.sex()))) return out;
        if ("wfl".equals(chart)) return curvesByLength(c, out);
        int from = 0;
        int to = points.isEmpty() ? (int) ChronoUnit.DAYS.between(c.dob(), clock.clinicDate(tenant.current())) : points.get(points.size() - 1).ageDays();
        List<double[]> rows = jdbc.query("SELECT age_days, l, m, s FROM growth_reference_lms WHERE indicator = ? AND sex = ? AND age_days BETWEEN ? AND ? " +
                        "AND ((age_days < ? AND standard = 'WHO2006') OR (age_days >= ? AND standard = 'WHO2007')) ORDER BY age_days",
                (rs, i) -> new double[]{rs.getInt("age_days"), rs.getDouble("l"), rs.getDouble("m"), rs.getDouble("s")}, chart, c.sex(), from, to,
                WHO2006_MAX_DAYS, WHO2006_MAX_DAYS);
        fill(out, rows);
        return out;
    }

    private Map<String, List<CurvePoint>> curvesByLength(Child c, Map<String, List<CurvePoint>> out) {
        int age = (int) ChronoUnit.DAYS.between(c.dob(), clock.clinicDate(tenant.current()));
        if (age >= WHO2006_MAX_DAYS) return out;
        List<double[]> rows = jdbc.query("SELECT length_cm, l, m, s FROM growth_reference_lms WHERE standard = 'WHO2006' AND indicator = 'wfl' AND sex = ? ORDER BY length_cm",
                (rs, i) -> new double[]{rs.getDouble("length_cm"), rs.getDouble("l"), rs.getDouble("m"), rs.getDouble("s")}, c.sex());
        fill(out, rows);
        return out;
    }

    private static void fill(Map<String, List<CurvePoint>> out, List<double[]> rows) {
        int step = Math.max(1, (rows.size() + MAX_CURVE_ROWS - 1) / MAX_CURVE_ROWS);
        String[] keys = {"p3", "p15", "p50", "p85", "p97"};
        for (int i = 0; i < rows.size(); i += step) {
            double[] r = rows.get(i);
            Lms lms = new Lms(r[1], r[2], r[3]);
            for (int j = 0; j < keys.length; j++) out.get(keys[j]).add(new CurvePoint(r[0], round2(GrowthMath.valueAt(GrowthMath.MAJOR_Z[j], lms))));
        }
    }

    /** The faltering rules on the latest point of a faltering chart (only wfa, lhfa and wfl carry rules). */
    static List<Alert> alerts(String chart, List<Point> points) {
        List<Alert> out = new ArrayList<>();
        if (!FALTERING_CHARTS.contains(chart)) return out;
        List<Point> scored = points.stream().filter(p -> p.z() != null).toList();
        if (scored.isEmpty()) return out;
        Point latest = scored.get(scored.size() - 1);
        if (GrowthMath.zBelowMinus2(latest.z())) out.add(new Alert(chart, "z_below_minus_2", latest.at(), latest.z()));
        if (scored.size() > 1 && GrowthMath.droppedTwoLines(scored.get(scored.size() - 2).percentile(), latest.percentile())) {
            out.add(new Alert(chart, "percentile_drop_2_lines", latest.at(), latest.z()));
        }
        return out;
    }

    /** The growth-watch list: children with an open entry, oldest first. */
    @Transactional(readOnly = true)
    public List<WatchEntry> watchList() {
        return jdbc.query("SELECT patient_id, indicator, reason, added_at FROM growth_watch WHERE tenant_id = ? AND cleared_at IS NULL ORDER BY added_at LIMIT 500",
                (rs, i) -> new WatchEntry(rs.getObject("patient_id", UUID.class), rs.getString("indicator"), rs.getString("reason"), rs.getTimestamp("added_at").toInstant()),
                tenant.current());
    }

    @Override
    @Transactional
    public void vitalsRecorded(UUID patientId, UUID staffId) {
        UUID t = tenant.current();
        Child c = child(patientId);
        if (c.dob() == null || c.dob().isBefore(clock.clinicDate(t).minusYears(CHILD_MAX_YEARS))) return;
        List<Vit> vitals = vitals(patientId);
        if (vitals.isEmpty()) return;
        Instant newest = vitals.get(vitals.size() - 1).at(); // the save just made carries the newest recorded_at
        for (String chart : FALTERING_CHARTS) {
            for (Alert a : alerts(chart, points(c, chart, vitals))) {
                if (!a.at().equals(newest)) continue; // only a measurement taken in this save raises an alert
                if (raise(t, staffId, patientId, a)) return; // one open watch entry per child
            }
        }
    }

    private boolean raise(UUID t, UUID staffId, UUID patientId, Alert a) {
        int added = jdbc.update("INSERT INTO growth_watch (tenant_id, patient_id, reason, indicator, added_at) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",
                t, patientId, a.rule(), a.indicator(), Timestamp.from(clock.now()));
        if (added == 0) return false;
        var actor = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("patientId", patientId);
        after.put("indicator", a.indicator());
        after.put("rule", a.rule());
        audit.record(t, "staff", staffId, actor.name(), actor.role(), null, "specialty.growth_alert_raised", "growth_watch", patientId, null, after);
        events.publish(t, DomainEventType.SPECIALTY_GROWTH_ALERT_RAISED, UUID.randomUUID(), // opaque alert id: the CloudEvent subject must not be the patient id
                 Map.of("tenantId", t, "patientRef", refs.refFor(patientId), "indicator", a.indicator()));
        return true;
    }
}

package com.nabd.hms.lab;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PHL-054: QC lots, targets, runs, results and violations. Every call names the tenant (RLS is the second lock). */
@Repository
class LabQcRepository {

    record Lot(UUID id, String material, String lotNo, java.time.LocalDate expiry) {
    }

    record Target(UUID testId, String testName, int level, BigDecimal mean, BigDecimal sd) {
    }

    record Point(UUID runId, Instant runAt, UUID testId, int level, BigDecimal value, BigDecimal z, UUID analyserId) {
    }

    record Violation(UUID id, UUID runId, UUID testId, String testName, UUID analyserId, String rule, String status, String correctiveAction,
                     String correctiveNote, Instant correctedAt, Instant resolvedAt, Instant runAt) {
    }

    record SummaryRow(UUID lotId, String material, String lotNo, UUID testId, String testName, int level, long n, BigDecimal mean, BigDecimal sd,
                      BigDecimal targetMean, BigDecimal targetSd) {
    }

    private final JdbcTemplate jdbc;

    LabQcRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    UUID insertLot(UUID tenantId, String material, String lotNo, java.time.LocalDate expiry, UUID by) {
        return jdbc.queryForObject("INSERT INTO lab_qc_lots (tenant_id, material, lot_no, expiry, created_by) VALUES (?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, material, lotNo, expiry, by);
    }

    void insertTarget(UUID tenantId, UUID lotId, Target t) {
        jdbc.update("INSERT INTO lab_qc_targets (lot_id, tenant_id, test_id, level, mean, sd) VALUES (?,?,?,?,?,?)", lotId, tenantId, t.testId(), t.level(), t.mean(), t.sd());
    }

    boolean testExists(UUID tenantId, UUID testId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM lab_tests WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, testId));
    }

    List<Lot> lots(UUID tenantId) {
        return jdbc.query("SELECT id, material, lot_no, expiry FROM lab_qc_lots WHERE tenant_id = ? ORDER BY created_at DESC, id DESC",
                (rs, i) -> new Lot(rs.getObject("id", UUID.class), rs.getString("material"), rs.getString("lot_no"), rs.getObject("expiry", java.time.LocalDate.class)), tenantId);
    }

    Optional<Lot> lot(UUID tenantId, UUID id) {
        return jdbc.query("SELECT id, material, lot_no, expiry FROM lab_qc_lots WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Lot(rs.getObject("id", UUID.class), rs.getString("material"), rs.getString("lot_no"), rs.getObject("expiry", java.time.LocalDate.class)), tenantId, id)
                .stream().findFirst();
    }

    List<Target> targets(UUID tenantId, UUID lotId) {
        return jdbc.query("SELECT g.test_id, t.name, g.level, g.mean, g.sd FROM lab_qc_targets g JOIN lab_tests t ON t.id = g.test_id WHERE g.tenant_id = ? AND g.lot_id = ? ORDER BY t.name, g.test_id, g.level",
                (rs, i) -> new Target(rs.getObject("test_id", UUID.class), rs.getString("name"), rs.getInt("level"), rs.getBigDecimal("mean"), rs.getBigDecimal("sd")), tenantId, lotId);
    }

    /** One run at a time per analyte and analyser, so two parallel entries cannot both read the same history. */
    void lockStream(UUID tenantId, UUID testId, UUID analyserId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {
        }, tenantId + ":" + testId + ":" + analyserId);
    }

    /** z-scores of the stream after the last corrective action, oldest first (at most 12: the longest rule needs 10 before the new point). */
    List<BigDecimal> history(UUID tenantId, UUID testId, UUID analyserId) {
        List<BigDecimal> z = new ArrayList<>(jdbc.queryForList(
                "SELECT r.z FROM lab_qc_results r JOIN lab_qc_runs u ON u.id = r.run_id WHERE r.tenant_id = ? AND r.test_id = ? "
                        + "AND u.analyser_id IS NOT DISTINCT FROM ? AND u.run_at > COALESCE((SELECT max(v.corrected_at) FROM lab_qc_violations v "
                        + "WHERE v.tenant_id = ? AND v.test_id = ? AND v.analyser_id IS NOT DISTINCT FROM ? AND v.status = 'reject'), '-infinity') "
                        + "ORDER BY u.run_at DESC, u.id DESC, r.level DESC LIMIT 12",
                BigDecimal.class, tenantId, testId, analyserId, tenantId, testId, analyserId));
        Collections.reverse(z);
        return z;
    }

    UUID insertRun(UUID tenantId, UUID analyserId, UUID lotId, UUID by, Instant at) {
        return jdbc.queryForObject("INSERT INTO lab_qc_runs (tenant_id, analyser_id, lot_id, entered_by, run_at) VALUES (?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, analyserId, lotId, by, Timestamp.from(at));
    }

    void insertResult(UUID tenantId, UUID runId, UUID testId, int level, BigDecimal value, BigDecimal z) {
        jdbc.update("INSERT INTO lab_qc_results (tenant_id, run_id, test_id, level, value, z) VALUES (?,?,?,?,?,?)", tenantId, runId, testId, level, value, z);
    }

    void insertViolation(UUID tenantId, UUID runId, UUID testId, UUID analyserId, String rule, String status) {
        jdbc.update("INSERT INTO lab_qc_violations (tenant_id, run_id, test_id, analyser_id, rule, status) VALUES (?,?,?,?,?,?)", tenantId, runId, testId, analyserId, rule, status);
    }

    /** A passing run lifts the blocks that already have a corrective action. Returns how many were lifted. */
    int resolve(UUID tenantId, UUID testId, UUID analyserId, UUID runId) {
        return jdbc.update("UPDATE lab_qc_violations SET resolved_at = now(), resolved_by_run = ? WHERE tenant_id = ? AND test_id = ? "
                + "AND analyser_id IS NOT DISTINCT FROM ? AND status = 'reject' AND resolved_at IS NULL AND corrective_action IS NOT NULL", runId, tenantId, testId, analyserId);
    }

    boolean runExists(UUID tenantId, UUID runId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM lab_qc_runs WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, runId));
    }

    /** Records the corrective action on every still-blocking rejection of the run. Returns the rows changed. */
    int correct(UUID tenantId, UUID runId, String action, String note, UUID by, Instant at) {
        return jdbc.update("UPDATE lab_qc_violations SET corrective_action = ?, corrective_note = ?, corrected_by = ?, corrected_at = ? "
                + "WHERE tenant_id = ? AND run_id = ? AND status = 'reject' AND resolved_at IS NULL", action, note, by, Timestamp.from(at), tenantId, runId);
    }

    /** passed or failed per test; failed = an unresolved rejection. */
    List<UUID> blockedTests(UUID tenantId, java.util.Collection<UUID> testIds) {
        if (testIds.isEmpty()) return List.of();
        return jdbc.queryForList("SELECT DISTINCT test_id FROM lab_qc_violations WHERE tenant_id = ? AND status = 'reject' AND resolved_at IS NULL AND test_id = ANY (?)",
                UUID.class, tenantId, testIds.toArray(UUID[]::new));
    }

    List<UUID> testsWithRuns(UUID tenantId, java.util.Collection<UUID> testIds) {
        if (testIds.isEmpty()) return List.of();
        return jdbc.queryForList("SELECT DISTINCT test_id FROM lab_qc_results WHERE tenant_id = ? AND test_id = ANY (?)", UUID.class, tenantId, testIds.toArray(UUID[]::new));
    }

    List<Point> points(UUID tenantId, UUID testId, UUID lotId, Instant from, Instant to) {
        return jdbc.query("SELECT r.run_id, u.run_at, r.test_id, r.level, r.value, r.z, u.analyser_id FROM lab_qc_results r JOIN lab_qc_runs u ON u.id = r.run_id "
                        + "WHERE r.tenant_id = ? AND r.test_id = ? AND u.lot_id = ? AND u.run_at >= ? AND u.run_at < ? ORDER BY u.run_at, u.id, r.level",
                (rs, i) -> new Point(rs.getObject("run_id", UUID.class), instant(rs.getTimestamp("run_at")), rs.getObject("test_id", UUID.class), rs.getInt("level"),
                        rs.getBigDecimal("value"), rs.getBigDecimal("z"), rs.getObject("analyser_id", UUID.class)),
                tenantId, testId, lotId, Timestamp.from(from), Timestamp.from(to));
    }

    List<Violation> violations(UUID tenantId, UUID testId, UUID lotId, Instant from, Instant to, boolean openOnly) {
        StringBuilder sql = new StringBuilder("SELECT v.id, v.run_id, v.test_id, t.name, v.analyser_id, v.rule, v.status, v.corrective_action, v.corrective_note, "
                + "v.corrected_at, v.resolved_at, u.run_at FROM lab_qc_violations v JOIN lab_qc_runs u ON u.id = v.run_id JOIN lab_tests t ON t.id = v.test_id WHERE v.tenant_id = ?");
        List<Object> args = new ArrayList<>(List.of(tenantId));
        if (testId != null) { sql.append(" AND v.test_id = ?"); args.add(testId); }
        if (lotId != null) { sql.append(" AND u.lot_id = ?"); args.add(lotId); }
        if (from != null) { sql.append(" AND u.run_at >= ?"); args.add(Timestamp.from(from)); }
        if (to != null) { sql.append(" AND u.run_at < ?"); args.add(Timestamp.from(to)); }
        if (openOnly) sql.append(" AND v.status = 'reject' AND v.resolved_at IS NULL");
        sql.append(" ORDER BY u.run_at DESC, v.id DESC LIMIT 500");
        return jdbc.query(sql.toString(), (rs, i) -> new Violation(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4),
                rs.getObject(5, UUID.class), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), instant(rs.getTimestamp(10)), instant(rs.getTimestamp(11)),
                instant(rs.getTimestamp(12))), args.toArray());
    }

    List<SummaryRow> summary(UUID tenantId, Instant from, Instant to) {
        return jdbc.query("SELECT l.id, l.material, l.lot_no, r.test_id, t.name, r.level, count(*) n, avg(r.value) mean, stddev_samp(r.value) sd, g.mean tmean, g.sd tsd "
                        + "FROM lab_qc_results r JOIN lab_qc_runs u ON u.id = r.run_id JOIN lab_qc_lots l ON l.id = u.lot_id JOIN lab_tests t ON t.id = r.test_id "
                        + "JOIN lab_qc_targets g ON g.lot_id = l.id AND g.test_id = r.test_id AND g.level = r.level "
                        + "WHERE r.tenant_id = ? AND u.run_at >= ? AND u.run_at < ? GROUP BY l.id, l.material, l.lot_no, r.test_id, t.name, r.level, g.mean, g.sd ORDER BY t.name, r.level, l.lot_no",
                (rs, i) -> new SummaryRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getObject(4, UUID.class), rs.getString(5), rs.getInt(6), rs.getLong(7),
                        rs.getBigDecimal(8), rs.getBigDecimal(9), rs.getBigDecimal(10), rs.getBigDecimal(11)), tenantId, Timestamp.from(from), Timestamp.from(to));
    }
}

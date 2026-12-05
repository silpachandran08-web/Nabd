package com.nabd.hms.specialty;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-046: register_definitions (Nabd default + clinic override) and register_enrolments. */
@Repository
class RegisterRepository {

    /** The effective register: the clinic's override when it has one, else the Nabd default. id is always the default's id. */
    record Def(UUID id, String condition, String name, List<String> codes, String measuresJson, Integer reviewDays, String targetsJson,
               boolean autoEnrol, boolean overridden) {
    }

    record Row(UUID enrolmentId, UUID patientId, String patientName, LocalDate nextReviewOn, Instant lastVisit,
               Integer bpSystolic, Integer bpDiastolic, Instant bpAt,
               BigDecimal glucose, String glucoseUnit, String glucoseContext, Instant glucoseAt) {
    }

    private static final String DEF = "SELECT d.id, d.condition, d.name, e.codes, e.measures::text, e.review_days, e.targets::text, e.auto_enrol, (o.id IS NOT NULL) "
            + "FROM register_definitions d LEFT JOIN register_definitions o ON o.base_id = d.id AND o.tenant_id = ? "
            + "JOIN register_definitions e ON e.id = coalesce(o.id, d.id) WHERE d.tenant_id IS NULL AND d.active ";

    private final JdbcTemplate jdbc;

    RegisterRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Def def(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        Array codes = rs.getArray(4);
        return new Def(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), Arrays.asList((String[]) codes.getArray()), rs.getString(5),
                (Integer) rs.getObject(6), rs.getString(7), rs.getBoolean(8), rs.getBoolean(9));
    }

    List<Def> defs(UUID tenantId) {
        return jdbc.query(DEF + "ORDER BY d.condition", RegisterRepository::def, tenantId);
    }

    Optional<Def> def(UUID tenantId, UUID registerId) {
        return jdbc.query(DEF + "AND d.id = ?", RegisterRepository::def, tenantId, registerId).stream().findFirst();
    }

    /** Writes the clinic's complete override (values already merged by the caller). */
    void saveOverride(UUID tenantId, UUID registerId, Integer reviewDays, String targetsJson, boolean autoEnrol, UUID staffId) {
        jdbc.update("INSERT INTO register_definitions (tenant_id, base_id, condition, name, codes, measures, review_days, targets, auto_enrol, updated_by) "
                + "SELECT ?, d.id, d.condition, d.name, d.codes, d.measures, ?, ?::jsonb, ?, ? FROM register_definitions d WHERE d.id = ? AND d.tenant_id IS NULL "
                + "ON CONFLICT (tenant_id, base_id) WHERE tenant_id IS NOT NULL DO UPDATE SET review_days = EXCLUDED.review_days, targets = EXCLUDED.targets, "
                + "auto_enrol = EXCLUDED.auto_enrol, updated_by = EXCLUDED.updated_by, updated_at = now()",
                tenantId, reviewDays, targetsJson, autoEnrol, staffId, registerId);
    }

    boolean patientExists(UUID tenantId, UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM patients WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, patientId));
    }

    /** Empty when the patient is already actively enrolled. */
    Optional<UUID> insertEnrolment(UUID tenantId, UUID patientId, UUID registerId, String source, UUID staffId, LocalDate nextReviewOn) {
        return jdbc.query("INSERT INTO register_enrolments (tenant_id, patient_id, register_id, source, enrolled_by, next_review_on) VALUES (?,?,?,?,?,?) "
                + "ON CONFLICT (tenant_id, register_id, patient_id) WHERE status = 'active' DO NOTHING RETURNING id",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, patientId, registerId, source, staffId, nextReviewOn == null ? null : Date.valueOf(nextReviewOn))
                .stream().findFirst();
    }

    /** Active enrolments' effective targets per patient, in condition order. */
    record PatientTargets(UUID patientId, String targetsJson) {
    }

    List<PatientTargets> targets(UUID tenantId, Collection<UUID> patientIds) {
        return jdbc.query("SELECT en.patient_id, t.targets::text FROM register_enrolments en JOIN register_definitions d ON d.id = en.register_id "
                + "LEFT JOIN register_definitions o ON o.base_id = d.id AND o.tenant_id = en.tenant_id JOIN register_definitions t ON t.id = coalesce(o.id, d.id) "
                + "WHERE en.tenant_id = ? AND en.status = 'active' AND en.patient_id = ANY (?) ORDER BY d.condition",
                (rs, i) -> new PatientTargets(rs.getObject(1, UUID.class), rs.getString(2)), tenantId, patientIds.toArray(UUID[]::new));
    }

    void rollReview(UUID tenantId, UUID patientId, LocalDate today) {
        jdbc.update("UPDATE register_enrolments e SET next_review_on = ?::date + r.review_days, overdue_notified_at = NULL "
                + "FROM (SELECT d.id AS base, CASE WHEN o.id IS NULL THEN d.review_days ELSE o.review_days END AS review_days FROM register_definitions d "
                + "LEFT JOIN register_definitions o ON o.base_id = d.id AND o.tenant_id = ? WHERE d.tenant_id IS NULL) r "
                + "WHERE e.tenant_id = ? AND e.patient_id = ? AND e.status = 'active' AND e.register_id = r.base AND r.review_days IS NOT NULL",
                Date.valueOf(today), tenantId, patientId, tenantId);
    }

    /** One keyset page ordered by (next review, id); prefilter is ReadScope.listPrefilter. A NULL next review sorts last. */
    List<Row> page(UUID tenantId, UUID registerId, boolean overdueOnly, LocalDate today, String prefilter, LocalDate afterDate, UUID afterId, int limit) {
        LocalDate after = afterDate == null ? LocalDate.of(1, 1, 1) : afterDate;
        return jdbc.query("SELECT e.id, e.patient_id, p.name, e.next_review_on, lv.at, b.bp_systolic, b.bp_diastolic, b.at, g.blood_sugar, g.glucose_unit, g.glucose_context, g.at "
                + "FROM register_enrolments e JOIN patients p ON p.tenant_id = e.tenant_id AND p.id = e.patient_id "
                + "LEFT JOIN LATERAL (SELECT max(recorded_at) AS at FROM vitals v WHERE v.tenant_id = e.tenant_id AND v.patient_id = e.patient_id) lv ON true "
                + "LEFT JOIN LATERAL (SELECT bp_systolic, bp_diastolic, recorded_at AS at FROM vitals v WHERE v.tenant_id = e.tenant_id AND v.patient_id = e.patient_id AND v.bp_systolic IS NOT NULL ORDER BY recorded_at DESC LIMIT 1) b ON true "
                + "LEFT JOIN LATERAL (SELECT blood_sugar, glucose_unit, glucose_context, recorded_at AS at FROM vitals v WHERE v.tenant_id = e.tenant_id AND v.patient_id = e.patient_id AND v.blood_sugar IS NOT NULL ORDER BY recorded_at DESC LIMIT 1) g ON true "
                + "WHERE e.tenant_id = ? AND e.register_id = ? AND e.status = 'active' "
                + (overdueOnly ? "AND e.next_review_on < ? " : "AND ?::date IS NOT NULL ")
                + "AND (coalesce(e.next_review_on, DATE '9999-12-31'), e.id) > (?::date, ?::uuid) " + prefilter
                + "ORDER BY coalesce(e.next_review_on, DATE '9999-12-31'), e.id LIMIT ?",
                (rs, i) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getDate(4) == null ? null : rs.getDate(4).toLocalDate(), ts(rs.getTimestamp(5)),
                        (Integer) rs.getObject(6), (Integer) rs.getObject(7), ts(rs.getTimestamp(8)),
                        rs.getBigDecimal(9), rs.getString(10), rs.getString(11), ts(rs.getTimestamp(12))),
                tenantId, registerId, Date.valueOf(today), Date.valueOf(after), afterId == null ? new UUID(0, 0) : afterId, limit);
    }

    private static Instant ts(java.sql.Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    /** Active enrolments whose review is overdue by the grace period and not yet turned into a recall; locked so two runs never both take one. */
    record Overdue(UUID id, UUID patientId, UUID registerId, String condition, LocalDate dueOn) {
    }

    List<Overdue> claimOverdue(UUID tenantId, LocalDate cutoff, int limit) {
        return jdbc.query("SELECT e.id, e.patient_id, e.register_id, d.condition, e.next_review_on FROM register_enrolments e JOIN register_definitions d ON d.id = e.register_id "
                + "WHERE e.tenant_id = ? AND e.status = 'active' AND e.next_review_on <= ? AND e.overdue_notified_at IS NULL ORDER BY e.next_review_on, e.id LIMIT ? FOR UPDATE OF e SKIP LOCKED",
                (rs, i) -> new Overdue(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getDate(5).toLocalDate()),
                tenantId, Date.valueOf(cutoff), limit);
    }

    void markNotified(UUID tenantId, UUID enrolmentId) {
        jdbc.update("UPDATE register_enrolments SET overdue_notified_at = now() WHERE tenant_id = ? AND id = ?", tenantId, enrolmentId);
    }
}

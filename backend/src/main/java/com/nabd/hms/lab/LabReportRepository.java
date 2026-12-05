package com.nabd.hms.lab;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** PHL-049: lab_reports, and the released results a report is made from. Every call names the tenant (RLS is the second lock). */
@Repository
class LabReportRepository {

    record Report(UUID id, UUID orderId, UUID patientId, int version, String status, boolean sensitive, boolean critical, UUID fileId,
                  String pdfSha256, String verifyCode, Instant dueAt, String releaseMode, Instant releasedAt, String patientNotice,
                  Instant createdAt, Instant acknowledgedAt, UUID createdBy, UUID orderingDoctorId) {
    }

    /** One released result with what the sheet prints beside it. */
    record Line(String accession, Instant collectedAt, Instant receivedAt, String code, String name, String method, BigDecimal value,
                String valueText, String unit, String flag, String comment, BigDecimal low, BigDecimal high, String textRange,
                boolean sensitive, boolean autoRelease, UUID validatedBy, Instant releasedAt, String performedAt) {
    }

    private static final String COLS = "r.id, r.order_id, r.patient_id, r.version, r.status, r.sensitive, r.critical, r.file_id, r.pdf_sha256, "
            + "r.verify_code, r.due_at, r.release_mode, r.released_at, r.patient_notice, r.created_at, r.acknowledged_at, r.created_by, o.ordering_doctor_id";
    private static final String FROM = " FROM lab_reports r JOIN lab_orders o ON o.tenant_id = r.tenant_id AND o.id = r.order_id ";
    private static final RowMapper<Report> REPORT = (rs, i) -> new Report(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
            rs.getObject("patient_id", UUID.class), rs.getInt("version"), rs.getString("status"), rs.getBoolean("sensitive"), rs.getBoolean("critical"),
            rs.getObject("file_id", UUID.class), rs.getString("pdf_sha256"), rs.getString("verify_code"), instant(rs.getTimestamp("due_at")),
            rs.getString("release_mode"), instant(rs.getTimestamp("released_at")), rs.getString("patient_notice"),
            instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("acknowledged_at")), rs.getObject("created_by", UUID.class),
            rs.getObject("ordering_doctor_id", UUID.class));

    private final JdbcTemplate jdbc;

    LabReportRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    /** The order's released and amended results, by sample then test code, each with the range version it was flagged against. */
    List<Line> lines(UUID tenantId, UUID orderId, String sex, int ageDays) {
        return jdbc.query("SELECT s.accession, s.collected_at, s.received_at, t.code, t.name, t.method, r.value_numeric, r.value_text, "
                        + "COALESCE(r.unit, t.unit) AS unit, r.flag, r.comment, rr.low, rr.high, rr.text_range, t.sensitive, t.auto_release_to_patient, "
                        + "r.validated_by, r.released_at, po.name AS performed_at "
                        + "FROM lab_results r JOIN lab_order_items i ON i.tenant_id = r.tenant_id AND i.id = r.order_item_id "
                        + "JOIN lab_tests t ON t.tenant_id = r.tenant_id AND t.id = r.test_id "
                        + "JOIN lab_samples s ON s.tenant_id = r.tenant_id AND s.id = r.sample_id "
                        + "LEFT JOIN lab_send_out_lines sl ON sl.tenant_id = r.tenant_id AND sl.order_item_id = r.order_item_id " // PHL-055: sent to a partner lab
                        + "LEFT JOIN lab_send_outs so ON so.tenant_id = sl.tenant_id AND so.id = sl.send_out_id "
                        + "LEFT JOIN lab_partner_labs po ON po.tenant_id = so.tenant_id AND po.id = so.partner_lab_id "
                        + "LEFT JOIN LATERAL (SELECT x.low, x.high, x.text_range FROM lab_reference_ranges x WHERE x.tenant_id = r.tenant_id "
                        + "  AND x.test_id = r.test_id AND x.version = r.range_version AND x.age_min_days <= ? AND (x.age_max_days IS NULL OR x.age_max_days > ?) "
                        + "  ORDER BY CASE WHEN x.sex = ? THEN 0 WHEN x.sex = 'any' THEN 1 ELSE 2 END LIMIT 1) rr ON true "
                        + "WHERE r.tenant_id = ? AND i.order_id = ? AND r.status IN ('released', 'amended') ORDER BY s.accession, t.code",
                (rs, n) -> new Line(rs.getString("accession"), instant(rs.getTimestamp("collected_at")), instant(rs.getTimestamp("received_at")),
                        rs.getString("code"), rs.getString("name"), rs.getString("method"), rs.getBigDecimal("value_numeric"), rs.getString("value_text"),
                        rs.getString("unit"), rs.getString("flag"), rs.getString("comment"), rs.getBigDecimal("low"), rs.getBigDecimal("high"),
                        rs.getString("text_range"), rs.getBoolean("sensitive"), rs.getBoolean("auto_release_to_patient"),
                        rs.getObject("validated_by", UUID.class), instant(rs.getTimestamp("released_at")), rs.getString("performed_at")),
                ageDays, ageDays, sex, tenantId, orderId);
    }

    Optional<String> pathologistRegistration(UUID tenantId, UUID staffId) {
        return jdbc.query("SELECT pathologist_registration_no FROM lab_settings WHERE tenant_id = ? AND pathologist_staff_id = ?",
                (rs, n) -> rs.getString(1), tenantId, staffId).stream().filter(s -> s != null && !s.isBlank()).findFirst();
    }

    Integer autoReleaseHours(UUID tenantId) {
        List<Integer> rows = jdbc.query("SELECT auto_release_hours FROM lab_settings WHERE tenant_id = ?", (rs, n) -> (Integer) rs.getObject(1), tenantId);
        return rows.isEmpty() ? null : rows.get(0); // a stream's findFirst() throws on a null (hours unset)
    }

    void setAutoReleaseHours(UUID tenantId, Integer hours) {
        jdbc.update("INSERT INTO lab_settings (tenant_id, auto_release_hours) VALUES (?, ?) ON CONFLICT (tenant_id) DO UPDATE "
                + "SET auto_release_hours = EXCLUDED.auto_release_hours, updated_at = now()", tenantId, hours);
    }

    /** Sets the two release flags of a test; false when the test does not exist. */
    boolean setReleasePolicy(UUID tenantId, UUID testId, boolean sensitive, boolean autoRelease) {
        return jdbc.update("UPDATE lab_tests SET sensitive = ?, auto_release_to_patient = ? WHERE tenant_id = ? AND id = ?",
                sensitive, autoRelease, tenantId, testId) == 1;
    }

    /** The newest report of the order (any status), with the lock the caller already holds on the order. */
    Optional<Report> latest(UUID tenantId, UUID orderId) {
        return jdbc.query("SELECT " + COLS + FROM + "WHERE r.tenant_id = ? AND r.order_id = ? ORDER BY r.version DESC LIMIT 1", REPORT, tenantId, orderId)
                .stream().findFirst();
    }

    Optional<Report> find(UUID tenantId, UUID id, boolean forUpdate) {
        return jdbc.query("SELECT " + COLS + FROM + "WHERE r.tenant_id = ? AND r.id = ?" + (forUpdate ? " FOR UPDATE OF r" : ""), REPORT, tenantId, id)
                .stream().findFirst();
    }

    /** The clinic that owns a verify code (public page: no tenant bound yet); null when no report has it. */
    UUID verifyTenant(String code) {
        return jdbc.queryForObject("SELECT lab_report_verify_tenant(?)", UUID.class, code);
    }

    /** status, version, created_at, pdf hash of the report with this verify code, plus the order's newest version. Tenant bound by the caller. */
    Optional<Map<String, Object>> byVerifyCode(UUID tenantId, String code) {
        return jdbc.queryForList("SELECT r.status, r.version, r.created_at, r.pdf_sha256, (SELECT max(x.version) FROM lab_reports x "
                + "WHERE x.tenant_id = r.tenant_id AND x.order_id = r.order_id) AS latest FROM lab_reports r WHERE r.tenant_id = ? AND r.verify_code = ?",
                tenantId, code).stream().findFirst();
    }

    UUID insert(UUID tenantId, UUID orderId, UUID patientId, int version, boolean sensitive, boolean critical, UUID fileId, String sha256,
                String verifyCode, Instant dueAt, UUID createdBy) {
        return jdbc.queryForObject("INSERT INTO lab_reports (tenant_id, order_id, patient_id, version, status, sensitive, critical, file_id, pdf_sha256, "
                        + "verify_code, due_at, created_by) VALUES (?,?,?,?, 'withheld', ?,?,?,?,?,?,?) RETURNING id", UUID.class,
                tenantId, orderId, patientId, version, sensitive, critical, fileId, sha256, verifyCode, dueAt == null ? null : Timestamp.from(dueAt), createdBy);
    }

    void supersede(UUID tenantId, UUID id) {
        jdbc.update("UPDATE lab_reports SET status = 'superseded', superseded_at = now(), due_at = NULL WHERE tenant_id = ? AND id = ?", tenantId, id);
    }

    void markReleased(UUID tenantId, UUID id, String mode, UUID by, UUID linkId, String notice) {
        jdbc.update("UPDATE lab_reports SET status = 'released', released_at = now(), release_mode = ?, released_by = ?, link_id = ?, patient_notice = ?, "
                + "due_at = NULL, notice_error = NULL WHERE tenant_id = ? AND id = ?", mode, by, linkId, notice, tenantId, id);
    }

    /** The release failed (no processing consent, no template): the report stays withheld, and the timer stops retrying it. */
    void markFailed(UUID tenantId, UUID id, String error) {
        jdbc.update("UPDATE lab_reports SET patient_notice = 'failed', notice_error = ?, due_at = NULL WHERE tenant_id = ? AND id = ?",
                error.length() > 300 ? error.substring(0, 300) : error, tenantId, id);
    }

    boolean acknowledge(UUID tenantId, UUID id, UUID staffId) {
        return jdbc.update("UPDATE lab_reports SET acknowledged_by = ?, acknowledged_at = now() WHERE tenant_id = ? AND id = ? AND acknowledged_at IS NULL",
                staffId, tenantId, id) == 1;
    }

    /** The doctor's inbox: newest first, current versions only unless {@code all}. */
    List<Report> inbox(UUID tenantId, UUID doctorId, boolean unreadOnly, int limit) {
        return jdbc.query("SELECT " + COLS + FROM + "WHERE r.tenant_id = ? AND o.ordering_doctor_id = ? AND r.status <> 'superseded'"
                + (unreadOnly ? " AND r.acknowledged_at IS NULL" : "") + " ORDER BY r.created_at DESC LIMIT ?", REPORT, tenantId, doctorId, limit);
    }

    int unread(UUID tenantId, UUID doctorId) {
        Integer n = jdbc.queryForObject("SELECT count(*) " + FROM + "WHERE r.tenant_id = ? AND o.ordering_doctor_id = ? AND r.status <> 'superseded' "
                + "AND r.acknowledged_at IS NULL", Integer.class, tenantId, doctorId);
        return n == null ? 0 : n;
    }

    /** Reports the lab can still release: withheld, oldest first. */
    List<Report> withheld(UUID tenantId, int limit) {
        return jdbc.query("SELECT " + COLS + FROM + "WHERE r.tenant_id = ? AND r.status = 'withheld' ORDER BY r.created_at LIMIT ?", REPORT, tenantId, limit);
    }

    List<UUID> dueIds(UUID tenantId, Instant now) {
        return jdbc.queryForList("SELECT id FROM lab_reports WHERE tenant_id = ? AND status = 'withheld' AND due_at IS NOT NULL AND due_at <= ? "
                + "AND sensitive = false ORDER BY due_at", UUID.class, tenantId, Timestamp.from(now));
    }
}

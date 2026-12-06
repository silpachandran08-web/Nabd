package com.nabd.hms.lab;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PHL-058: referrer sharing and the referrals roll-up. Every query names the tenant; RLS is the second wall. */
@Repository
class LabReferralRepository {

    /** The order's referrer and whether the patient said yes to sharing. */
    record Target(UUID doctorId, boolean consent, boolean shareReports, String email, String phone) {
    }

    /** What the public link opens: the stored report file and the hash recorded when it was made. */
    record Open(UUID shareId, UUID fileId, String pdfSha256) {
    }

    record Row(UUID doctorId, String name, String regNo, boolean shareReports, String email, String phone, int orders, int tests, java.math.BigDecimal revenue) {
    }

    private static final RowMapper<Row> ROW = (rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("reg_no"),
            rs.getBoolean("share_reports"), rs.getString("email"), rs.getString("phone"), rs.getInt("orders"), rs.getInt("tests"), rs.getBigDecimal("revenue"));

    private final JdbcTemplate jdbc;

    LabReferralRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Target> target(UUID tenantId, UUID orderId) {
        return jdbc.query("SELECT d.id, o.share_with_referrer, d.share_reports, d.email, d.phone FROM lab_orders o "
                + "JOIN lab_referring_doctors d ON d.tenant_id = o.tenant_id AND d.id = o.referring_doctor_id WHERE o.tenant_id = ? AND o.id = ?",
                (rs, i) -> new Target(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getBoolean(3), rs.getString(4), rs.getString(5)),
                tenantId, orderId).stream().findFirst();
    }

    /** false when this report version was already shared (a repeat of the release is a no-op). */
    boolean insertShare(UUID tenantId, UUID reportId, UUID orderId, UUID doctorId, String tokenHash, String channel, Instant expiresAt) {
        return jdbc.update("INSERT INTO lab_referrer_shares (tenant_id, report_id, order_id, referring_doctor_id, token_hash, channel, expires_at) "
                + "VALUES (?,?,?,?,?,?,?) ON CONFLICT (tenant_id, report_id) DO NOTHING", tenantId, reportId, orderId, doctorId, tokenHash, channel,
                Timestamp.from(expiresAt)) == 1;
    }

    /** A newer version of the report replaced it: the doctor's old link ends. */
    int revokeForOrder(UUID tenantId, UUID orderId) {
        return jdbc.update("UPDATE lab_referrer_shares SET revoked_at = now() WHERE tenant_id = ? AND order_id = ? AND revoked_at IS NULL", tenantId, orderId);
    }

    /** Sharing switched off for a doctor: their live links end now. */
    int revokeForDoctor(UUID tenantId, UUID doctorId) {
        return jdbc.update("UPDATE lab_referrer_shares SET revoked_at = now() WHERE tenant_id = ? AND referring_doctor_id = ? AND revoked_at IS NULL", tenantId, doctorId);
    }

    /** Only a live link to a released report opens. */
    Optional<Open> byToken(UUID tenantId, String tokenHash) {
        return jdbc.query("SELECT s.id, r.file_id, r.pdf_sha256 FROM lab_referrer_shares s JOIN lab_reports r ON r.tenant_id = s.tenant_id AND r.id = s.report_id "
                + "WHERE s.tenant_id = ? AND s.token_hash = ? AND s.revoked_at IS NULL AND s.expires_at > now() AND r.status = 'released'",
                (rs, i) -> new Open(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)), tenantId, tokenHash).stream().findFirst();
    }

    void markOpened(UUID tenantId, UUID shareId) {
        jdbc.update("UPDATE lab_referrer_shares SET opened_at = COALESCE(opened_at, now()), open_count = open_count + 1 WHERE tenant_id = ? AND id = ?", tenantId, shareId);
    }

    /** false when the doctor does not exist. */
    boolean updateSharing(UUID tenantId, UUID doctorId, boolean shareReports, String email, String phone) {
        return jdbc.update("UPDATE lab_referring_doctors SET share_reports = ?, email = ?, phone = ? WHERE tenant_id = ? AND id = ?",
                shareReports, email, phone, tenantId, doctorId) == 1;
    }

    /** Non-cancelled referred orders in [from, to), per doctor. Revenue is the list price of the tests ordered (before discount and tax). */
    List<Row> roll(UUID tenantId, Instant from, Instant to) {
        return jdbc.query("SELECT d.id, d.name, d.reg_no, d.share_reports, d.email, d.phone, count(DISTINCT o.id) AS orders, "
                + "count(i.id) FILTER (WHERE i.status <> 'cancelled') AS tests, "
                + "COALESCE(sum(i.price_snapshot) FILTER (WHERE i.status <> 'cancelled'), 0) AS revenue "
                + "FROM lab_orders o JOIN lab_referring_doctors d ON d.tenant_id = o.tenant_id AND d.id = o.referring_doctor_id "
                + "LEFT JOIN lab_order_items i ON i.tenant_id = o.tenant_id AND i.order_id = o.id "
                + "WHERE o.tenant_id = ? AND o.status <> 'cancelled' AND o.ordered_at >= ? AND o.ordered_at < ? "
                + "GROUP BY d.id, d.name, d.reg_no, d.share_reports, d.email, d.phone, d.name_key ORDER BY revenue DESC, d.name_key",
                ROW, tenantId, Timestamp.from(from), Timestamp.from(to));
    }
}

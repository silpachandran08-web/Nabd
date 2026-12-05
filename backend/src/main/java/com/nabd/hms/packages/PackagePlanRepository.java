package com.nabd.hms.packages;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** FIN-026: package_payment_plans and package_instalments. */
@Repository
class PackagePlanRepository {

    record PlanRow(UUID id, UUID instanceId, String kind, long totalMinor, String currency, String status,
                   String taxPoint, Instant agreedAt, String agreedChannel) {
    }

    record InstalmentRow(UUID id, int seq, LocalDate dueOn, long amountMinor, String status, Instant paidAt) {
    }

    private final JdbcTemplate jdbc;

    PackagePlanRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insertPlan(UUID id, UUID tenantId, UUID instanceId, long totalMinor, String currency, int intervalDays) {
        jdbc.update("INSERT INTO package_payment_plans (id, tenant_id, instance_id, kind, total_minor, currency, interval_days) " +
                "VALUES (?,?,?,'instalments',?,?,?)", id, tenantId, instanceId, totalMinor, currency, intervalDays);
    }

    void insertInstalment(UUID tenantId, UUID planId, int seq, LocalDate dueOn, long amountMinor) {
        jdbc.update("INSERT INTO package_instalments (tenant_id, plan_id, seq, due_on, amount_minor) VALUES (?,?,?,?,?)",
                tenantId, planId, seq, Date.valueOf(dueOn), amountMinor);
    }

    Optional<PlanRow> findPlan(UUID tenantId, UUID instanceId) {
        return jdbc.query("SELECT id, instance_id, kind, total_minor, currency, status, tax_point, agreed_at, agreed_channel " +
                        "FROM package_payment_plans WHERE tenant_id = ? AND instance_id = ?",
                (rs, i) -> new PlanRow(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("instance_id")),
                        rs.getString("kind"), rs.getLong("total_minor"), rs.getString("currency"), rs.getString("status"),
                        rs.getString("tax_point"),
                        rs.getTimestamp("agreed_at") == null ? null : rs.getTimestamp("agreed_at").toInstant(), rs.getString("agreed_channel")),
                tenantId, instanceId).stream().findFirst();
    }

    List<InstalmentRow> listInstalments(UUID tenantId, UUID planId) {
        return jdbc.query("SELECT id, seq, due_on, amount_minor, status, paid_at FROM package_instalments " +
                        "WHERE tenant_id = ? AND plan_id = ? ORDER BY seq",
                (rs, i) -> new InstalmentRow(UUID.fromString(rs.getString("id")), rs.getInt("seq"),
                        rs.getDate("due_on").toLocalDate(), rs.getLong("amount_minor"), rs.getString("status"),
                        rs.getTimestamp("paid_at") == null ? null : rs.getTimestamp("paid_at").toInstant()),
                tenantId, planId);
    }

    /** One winner: only a pending plan can be agreed, so a repeat or a race gets 0 rows. */
    boolean markAgreed(UUID tenantId, UUID planId, String channel, UUID staffId, String evidenceRef) {
        return jdbc.update("UPDATE package_payment_plans SET status = 'active', agreed_at = now(), agreed_channel = ?, agreed_by = ?, " +
                "evidence_ref = ? WHERE tenant_id = ? AND id = ? AND status = 'pending_agreement'",
                channel, staffId, evidenceRef, tenantId, planId) == 1;
    }

    /** One winner per instalment: only a 'due' one is paid. */
    boolean markPaid(UUID tenantId, UUID instalmentId, UUID paymentId) {
        return jdbc.update("UPDATE package_instalments SET status = 'paid', payment_id = ?, paid_at = now(), attempts = attempts + 1, " +
                "last_attempt_at = now() WHERE tenant_id = ? AND id = ? AND status = 'due'", paymentId, tenantId, instalmentId) == 1;
    }

    void complete(UUID tenantId, UUID planId) {
        jdbc.update("UPDATE package_payment_plans SET status = 'completed' WHERE tenant_id = ? AND id = ?", tenantId, planId);
    }

    /** The newest payment on the invoice (the one just recorded under the invoice row lock). */
    UUID latestPayment(UUID tenantId, UUID invoiceId) {
        return jdbc.queryForObject("SELECT id FROM invoice_payments WHERE tenant_id = ? AND invoice_id = ? ORDER BY recorded_at DESC, id LIMIT 1",
                UUID.class, tenantId, invoiceId);
    }

    /** Paid and unpaid minor units of the live plans (agreed or awaiting agreement) of active packages. */
    long[] liveTotals(UUID tenantId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN n.status = 'paid' THEN n.amount_minor END), 0), " +
                "COALESCE(SUM(CASE WHEN n.status = 'due' THEN n.amount_minor END), 0) " +
                "FROM package_instalments n JOIN package_payment_plans p ON p.id = n.plan_id AND p.tenant_id = n.tenant_id " +
                "JOIN package_instances i ON i.id = p.instance_id AND i.tenant_id = p.tenant_id " +
                "WHERE n.tenant_id = ? AND i.status = 'active' AND p.status IN ('pending_agreement', 'active', 'completed')",
                (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)}, tenantId);
    }
}

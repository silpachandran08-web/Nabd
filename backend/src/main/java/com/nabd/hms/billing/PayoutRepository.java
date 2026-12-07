package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.Payouts;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** FIN-033: payout rules, statements, lines and adjustments. The tenant is bound by the caller's transaction (RLS); every query also names it. */
@Repository
class PayoutRepository {

    record RuleRow(UUID id, UUID doctorId, String scope, String ref, String basis, BigDecimal percent, Long fixedMinor, LocalDate from, LocalDate to) {
    }

    record StatementRow(UUID id, UUID doctorId, String period, String status, long grossMinor, long shareMinor, long adjustmentsMinor,
                        String currency, Instant approvedAt) {
    }

    /** One source line of a statement before it is stored. */
    record NewLine(UUID invoiceLineId, UUID creditNoteLineId, long basisMinor, long shareMinor, UUID ruleId) {
    }

    /** An invoice line (or a credit-note line, with a negative sign) as the rules see it. */
    record Source(UUID invoiceLineId, UUID creditNoteLineId, String chargeCode, String category, int quantity, long taxableMinor, long invoiceTotalMinor,
                  long collectedMinor, Instant at, String currency) {
    }

    private final JdbcTemplate jdbc;

    PayoutRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- rules ----

    List<RuleRow> activeRules(UUID tenantId, UUID doctorId) {
        return jdbc.query("SELECT id, doctor_id, scope, scope_ref, basis, percent, fixed_minor, effective_from, effective_to FROM payout_rules "
                + "WHERE tenant_id = ? AND doctor_id = ? AND retired_at IS NULL ORDER BY effective_from, id", this::rule, tenantId, doctorId);
    }

    List<UUID> doctorsWithRules(UUID tenantId) {
        return jdbc.queryForList("SELECT DISTINCT doctor_id FROM payout_rules WHERE tenant_id = ? AND retired_at IS NULL", UUID.class, tenantId);
    }

    boolean ruleUsed(UUID tenantId, UUID ruleId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM payout_statement_lines WHERE tenant_id = ? AND rule_id = ?)",
                Boolean.class, tenantId, ruleId));
    }

    void deleteRule(UUID tenantId, UUID id) {
        jdbc.update("DELETE FROM payout_rules WHERE tenant_id = ? AND id = ?", tenantId, id);
    }

    void retireRule(UUID tenantId, UUID id) {
        jdbc.update("UPDATE payout_rules SET retired_at = now() WHERE tenant_id = ? AND id = ?", tenantId, id);
    }

    void insertRule(UUID tenantId, UUID doctorId, Payouts.Rule r, UUID by) {
        jdbc.update("INSERT INTO payout_rules (tenant_id, doctor_id, scope, scope_ref, basis, percent, fixed_minor, effective_from, effective_to, created_by) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?)", tenantId, doctorId, r.scope(), r.ref(), r.basis(), r.percent(), r.fixedMinor(), r.effectiveFrom(),
                r.effectiveTo(), by);
    }

    boolean doctorExists(UUID tenantId, UUID doctorId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM staff WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, doctorId));
    }

    private RuleRow rule(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new RuleRow(rs.getObject("id", UUID.class), rs.getObject("doctor_id", UUID.class), rs.getString("scope"), rs.getString("scope_ref"),
                rs.getString("basis"), rs.getBigDecimal("percent"), (Long) rs.getObject("fixed_minor"), rs.getObject("effective_from", LocalDate.class),
                rs.getObject("effective_to", LocalDate.class));
    }

    // ---- sources ----

    /** Net money recorded against the doctor's invoices in the window (refund rows are negative), one row per invoice line. */
    List<Source> collectedSources(UUID tenantId, UUID doctorId, Instant from, Instant to) {
        return jdbc.query("""
                SELECT l.id AS line_id, l.charge_code, l.category, l.quantity, COALESCE(l.taxable_minor, to_minor(l.line_total, i.currency)) AS taxable,
                       i.total_minor, p.net, p.at, i.currency
                FROM invoices i
                JOIN (SELECT invoice_id, SUM(amount_minor) AS net, MAX(recorded_at) AS at FROM invoice_payments
                      WHERE tenant_id = ? AND recorded_at >= ? AND recorded_at < ? GROUP BY invoice_id HAVING SUM(amount_minor) <> 0) p ON p.invoice_id = i.id
                JOIN invoice_line_items l ON l.tenant_id = i.tenant_id AND l.invoice_id = i.id
                WHERE i.tenant_id = ? AND i.doctor_id = ? AND i.total_minor > 0
                ORDER BY i.created_at, l.display_order, l.id
                """, (rs, n) -> new Source(rs.getObject("line_id", UUID.class), null, rs.getString("charge_code"), rs.getString("category"),
                        rs.getInt("quantity"), rs.getLong("taxable"), rs.getLong("total_minor"), rs.getLong("net"),
                        rs.getTimestamp("at").toInstant(), rs.getString("currency")),
                tenantId, Timestamp.from(from), Timestamp.from(to), tenantId, doctorId);
    }

    /** Lines of invoices created in the window (not void or cancelled). */
    List<Source> billedSources(UUID tenantId, UUID doctorId, Instant from, Instant to) {
        return jdbc.query("""
                SELECT l.id AS line_id, l.charge_code, l.category, l.quantity, COALESCE(l.taxable_minor, to_minor(l.line_total, i.currency)) AS taxable,
                       i.total_minor, i.created_at AS at, i.currency
                FROM invoices i JOIN invoice_line_items l ON l.tenant_id = i.tenant_id AND l.invoice_id = i.id
                WHERE i.tenant_id = ? AND i.doctor_id = ? AND i.created_at >= ? AND i.created_at < ? AND i.status NOT IN ('void', 'cancelled')
                ORDER BY i.created_at, l.display_order, l.id
                """, (rs, n) -> new Source(rs.getObject("line_id", UUID.class), null, rs.getString("charge_code"), rs.getString("category"),
                        rs.getInt("quantity"), rs.getLong("taxable"), rs.getLong("total_minor"), 0, rs.getTimestamp("at").toInstant(), rs.getString("currency")),
                tenantId, doctorId, Timestamp.from(from), Timestamp.from(to));
    }

    /** Credit-note lines issued in the window against the doctor's invoices. */
    List<Source> creditSources(UUID tenantId, UUID doctorId, Instant from, Instant to) {
        return jdbc.query("""
                SELECT c.id AS cl_id, l.charge_code, l.category, c.quantity, c.taxable_minor AS taxable, i.total_minor, n.issued_at AS at, i.currency
                FROM credit_notes n
                JOIN invoices i ON i.tenant_id = n.tenant_id AND i.id = n.invoice_id
                JOIN credit_note_lines c ON c.tenant_id = n.tenant_id AND c.credit_note_id = n.id
                JOIN invoice_line_items l ON l.tenant_id = c.tenant_id AND l.id = c.invoice_line_id
                WHERE n.tenant_id = ? AND i.doctor_id = ? AND n.issued_at >= ? AND n.issued_at < ?
                ORDER BY n.issued_at, c.id
                """, (rs, n) -> new Source(null, rs.getObject("cl_id", UUID.class), rs.getString("charge_code"), rs.getString("category"),
                        rs.getInt("quantity"), rs.getLong("taxable"), rs.getLong("total_minor"), 0, rs.getTimestamp("at").toInstant(), rs.getString("currency")),
                tenantId, doctorId, Timestamp.from(from), Timestamp.from(to));
    }

    // ---- statements ----

    Optional<StatementRow> statement(UUID tenantId, UUID doctorId, String period) {
        return jdbc.query(STATEMENT + "WHERE tenant_id = ? AND doctor_id = ? AND period = ?", this::statement, tenantId, doctorId, period).stream().findFirst();
    }

    Optional<StatementRow> statement(UUID tenantId, UUID id) {
        return jdbc.query(STATEMENT + "WHERE tenant_id = ? AND id = ?", this::statement, tenantId, id).stream().findFirst();
    }

    Optional<StatementRow> lockStatement(UUID tenantId, UUID id) {
        return jdbc.query(STATEMENT + "WHERE tenant_id = ? AND id = ? FOR UPDATE", this::statement, tenantId, id).stream().findFirst();
    }

    List<StatementRow> list(UUID tenantId, String period, UUID doctorId, String afterPeriod, UUID afterId, int limit) {
        return jdbc.query(STATEMENT + "WHERE tenant_id = ? AND (?::text IS NULL OR period = ?) AND (?::uuid IS NULL OR doctor_id = ?) "
                        + "AND (?::text IS NULL OR (period, id) < (?, ?)) ORDER BY period DESC, id DESC LIMIT ?", this::statement,
                tenantId, period, period, doctorId, doctorId, afterPeriod, afterPeriod, afterId, limit);
    }

    void deleteDraft(UUID tenantId, UUID id) {
        jdbc.update("DELETE FROM payout_statements WHERE tenant_id = ? AND id = ? AND status = 'draft'", tenantId, id);
    }

    UUID insertDraft(UUID tenantId, UUID doctorId, String period, long gross, long share, String currency) {
        return jdbc.queryForObject("INSERT INTO payout_statements (tenant_id, doctor_id, period, gross_minor, share_minor, currency) VALUES (?,?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, doctorId, period, gross, share, currency);
    }

    void insertLines(UUID tenantId, UUID statementId, List<NewLine> lines) {
        jdbc.batchUpdate("INSERT INTO payout_statement_lines (tenant_id, statement_id, invoice_line_id, credit_note_line_id, basis_minor, share_minor, rule_id) "
                + "VALUES (?,?,?,?,?,?,?)", lines.stream().map(l -> new Object[]{tenantId, statementId, l.invoiceLineId(), l.creditNoteLineId(), l.basisMinor(),
                l.shareMinor(), l.ruleId()}).toList());
    }

    void insertAdjustment(UUID tenantId, UUID statementId, long amountMinor, String reason, UUID by) {
        jdbc.update("INSERT INTO payout_statement_adjustments (tenant_id, statement_id, amount_minor, reason, created_by) VALUES (?,?,?,?,?)",
                tenantId, statementId, amountMinor, reason, by);
    }

    /** Moves a draft to approved; the unique assertion id makes a replayed step-up token fail with a duplicate key. */
    int approve(UUID tenantId, UUID id, long adjustmentsMinor, UUID by, UUID assertionId) {
        return jdbc.update("UPDATE payout_statements SET status = 'approved', adjustments_minor = ?, approved_by = ?, approved_at = now(), approval_assertion_id = ? "
                + "WHERE tenant_id = ? AND id = ? AND status = 'draft'", adjustmentsMinor, by, assertionId, tenantId, id);
    }

    List<Payouts.Line> lines(UUID tenantId, UUID statementId) {
        return jdbc.query("""
                SELECT CASE WHEN s.credit_note_line_id IS NULL THEN 'invoice' ELSE 'credit_note' END AS kind,
                       COALESCE(i.invoice_number, i2.invoice_number) AS invoice_number, COALESCE(l.charge_code, l2.charge_code) AS charge_code,
                       COALESCE(l.charge_name, l2.charge_name) AS charge_name, s.basis_minor, s.share_minor, s.rule_id
                FROM payout_statement_lines s
                LEFT JOIN invoice_line_items l ON l.id = s.invoice_line_id LEFT JOIN invoices i ON i.id = l.invoice_id
                LEFT JOIN credit_note_lines c ON c.id = s.credit_note_line_id LEFT JOIN invoice_line_items l2 ON l2.id = c.invoice_line_id
                LEFT JOIN invoices i2 ON i2.id = l2.invoice_id
                WHERE s.tenant_id = ? AND s.statement_id = ? ORDER BY COALESCE(i.invoice_number, i2.invoice_number), s.id
                """, (rs, n) -> new Payouts.Line(rs.getString("kind"), rs.getString("invoice_number"), rs.getString("charge_code"), rs.getString("charge_name"),
                rs.getLong("basis_minor"), rs.getLong("share_minor"), rs.getObject("rule_id", UUID.class)), tenantId, statementId);
    }

    List<Payouts.AdjustmentItem> adjustments(UUID tenantId, UUID statementId) {
        return jdbc.query("SELECT amount_minor, reason, created_at FROM payout_statement_adjustments WHERE tenant_id = ? AND statement_id = ? ORDER BY created_at, id",
                (rs, n) -> new Payouts.AdjustmentItem(rs.getLong("amount_minor"), rs.getString("reason"), rs.getTimestamp("created_at").toInstant()), tenantId, statementId);
    }

    private static final String STATEMENT = "SELECT id, doctor_id, period, status, gross_minor, share_minor, adjustments_minor, currency, approved_at FROM payout_statements ";

    private StatementRow statement(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        Timestamp at = rs.getTimestamp("approved_at");
        return new StatementRow(rs.getObject("id", UUID.class), rs.getObject("doctor_id", UUID.class), rs.getString("period"), rs.getString("status"),
                rs.getLong("gross_minor"), rs.getLong("share_minor"), rs.getLong("adjustments_minor"), rs.getString("currency"), at == null ? null : at.toInstant());
    }
}

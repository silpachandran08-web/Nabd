package com.nabd.hms.reports;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

/**
 * ADM-050: the month's GST/VAT return figures for one facility (series are facility scoped, so facility = branch; the owner switches
 * branch to see another). Finalised = every invoice not void/cancelled, dated by clinic month; credit notes by their issue month.
 * Everything is minor units read from what the tax engine stored (invoice_line_taxes, credit_note_lines.taxes): nothing is recomputed,
 * no rate or rule lives here. No patient data is read.
 * shortcut: Saudi Arabia "Saudi national 0%" is told apart from other nil lines only by tax_category; the nationality reason is not stored on a
 * line yet (DECISIONS_PENDING), so Saudi 0% lines show as zeroRated and non-Saudi 15% lines as their own rate row.
 */
@Service
@Transactional(readOnly = true)
public class TaxSummaryService {

    public record RateRow(String sacHsn, String taxType, BigDecimal ratePercent, long taxableMinor, long taxMinor,
                          long creditTaxableMinor, long creditTaxMinor) {
    }

    public record CreditNotes(int count, long taxableMinor, long taxMinor, long totalMinor) {
    }

    public record SeriesRange(String kind, String prefix, int count, String firstNumber, String lastNumber) {
    }

    /** Net values already have credit notes taken off. */
    @io.swagger.v3.oas.annotations.media.Schema(name = "TaxSummary")
    public record Summary(String month, String currency, UUID taxRegistrationId, int invoiceCount,
                          long taxableMinor, long exemptMinor, long zeroRatedMinor, long outputTaxMinor,
                          List<RateRow> byRate, CreditNotes creditNotes, List<SeriesRange> seriesRanges) {
    }

    private final JdbcTemplate jdbc;
    private final ClinicClock clock;

    TaxSummaryService(JdbcTemplate jdbc, ClinicClock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Summary summary(UUID tenant, String month, UUID taxRegistrationId) {
        YearMonth ym;
        try {
            ym = YearMonth.parse(month);
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-month", "Invalid month", "month must look like 2026-09.");
        }
        var reg = jdbc.query("SELECT tax_registration_id FROM tenants WHERE id = ?",
                (rs, i) -> rs.getObject(1, UUID.class), tenant);
        UUID own = reg.isEmpty() ? null : reg.get(0);
        if (taxRegistrationId != null && !taxRegistrationId.equals(own)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "tax-registration-not-found", "Tax registration not found", "No such tax registration for this facility.");
        }
        ZoneId zone = clock.zone(tenant);
        Timestamp s = Timestamp.from(ClinicClock.startOf(ym.atDay(1), zone));
        Timestamp e = Timestamp.from(ClinicClock.startOf(ym.plusMonths(1).atDay(1), zone));
        String currency = jdbc.queryForObject("SELECT tenant_currency(?)", String.class, tenant);

        // Taxable value is stored once per line, so category totals read the lines and rate rows read the components.
        long[] cat = new long[3]; // taxable, exempt, zero-rated: net of credit notes
        String catSql = """
                SELECT cat, sum(v) FROM (
                  SELECT coalesce(l.tax_category, 'taxable') AS cat, coalesce(l.taxable_minor, 0) AS v
                    FROM invoice_line_items l JOIN invoices i ON i.id = l.invoice_id
                   WHERE l.tenant_id = ? AND i.status NOT IN ('void', 'cancelled') AND i.created_at >= ? AND i.created_at < ?
                  UNION ALL
                  SELECT coalesce(l.tax_category, 'taxable'), -c.taxable_minor
                    FROM credit_note_lines c JOIN credit_notes n ON n.id = c.credit_note_id JOIN invoice_line_items l ON l.id = c.invoice_line_id
                   WHERE c.tenant_id = ? AND n.issued_at >= ? AND n.issued_at < ?) x GROUP BY cat""";
        jdbc.query(catSql, rs -> {
            long v = rs.getLong(2);
            switch (rs.getString(1)) {
                case "exempt" -> cat[1] += v;
                case "nil", "zero_rated" -> cat[2] += v;
                case "taxable" -> cat[0] += v;
                default -> { } // out_of_scope is not a return figure
            }
        }, tenant, s, e, tenant, s, e);

        List<RateRow> rates = jdbc.query("""
                SELECT sac, tax_type, rate, sum(g_taxable) g_taxable, sum(g_tax) g_tax, sum(c_taxable) c_taxable, sum(c_tax) c_tax FROM (
                  SELECT coalesce(l.sac_hsn, '') AS sac, t.tax_type, t.rate, t.taxable_minor AS g_taxable, t.amount_minor AS g_tax, 0::bigint AS c_taxable, 0::bigint AS c_tax
                    FROM invoice_line_taxes t JOIN invoice_line_items l ON l.id = t.line_id JOIN invoices i ON i.id = l.invoice_id
                   WHERE t.tenant_id = ? AND i.status NOT IN ('void', 'cancelled') AND i.created_at >= ? AND i.created_at < ?
                  UNION ALL
                  SELECT coalesce(l.sac_hsn, ''), e->>'type', (e->>'ratePercent')::numeric, 0, 0, c.taxable_minor, (e->>'amountMinor')::bigint
                    FROM credit_note_lines c JOIN credit_notes n ON n.id = c.credit_note_id JOIN invoice_line_items l ON l.id = c.invoice_line_id,
                         jsonb_array_elements(c.taxes) e
                   WHERE c.tenant_id = ? AND n.issued_at >= ? AND n.issued_at < ?) x
                GROUP BY sac, tax_type, rate ORDER BY sac, tax_type, rate""",
                (rs, i) -> new RateRow(rs.getString("sac"), rs.getString("tax_type"), rs.getBigDecimal("rate"),
                        rs.getLong("g_taxable") - rs.getLong("c_taxable"), rs.getLong("g_tax") - rs.getLong("c_tax"), rs.getLong("c_taxable"), rs.getLong("c_tax")),
                tenant, s, e, tenant, s, e);
        long outputTax = rates.stream().mapToLong(RateRow::taxMinor).sum();

        CreditNotes cn = jdbc.queryForObject("SELECT count(*), coalesce(sum(taxable_minor), 0), coalesce(sum(tax_minor), 0), coalesce(sum(total_minor), 0) FROM credit_notes WHERE tenant_id = ? AND issued_at >= ? AND issued_at < ?",
                (rs, i) -> new CreditNotes(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)), tenant, s, e);
        int invoices = jdbc.queryForObject("SELECT count(*) FROM invoices WHERE tenant_id = ? AND status NOT IN ('void', 'cancelled') AND created_at >= ? AND created_at < ?", Integer.class, tenant, s, e);

        // First and last number in allocation order per series (legacy rows without a series fall back to creation order).
        List<SeriesRange> ranges = jdbc.query("""
                SELECT kind, prefix, count(*) n, (array_agg(num ORDER BY ord, at))[1] AS first, (array_agg(num ORDER BY ord DESC, at DESC))[1] AS last FROM (
                  SELECT 'invoice' AS kind, coalesce(sr.prefix, '') AS prefix, i.invoice_number AS num, coalesce(i.series_number, 0) AS ord, i.created_at AS at
                    FROM invoices i LEFT JOIN invoice_series sr ON sr.id = i.invoice_series_id
                   WHERE i.tenant_id = ? AND i.status NOT IN ('void', 'cancelled') AND i.created_at >= ? AND i.created_at < ?
                  UNION ALL
                  SELECT 'credit_note', coalesce(sr.prefix, ''), n.number, 0, n.issued_at
                    FROM credit_notes n LEFT JOIN invoice_series sr ON sr.id = n.series_id
                   WHERE n.tenant_id = ? AND n.issued_at >= ? AND n.issued_at < ?) x
                GROUP BY kind, prefix ORDER BY kind, prefix""",
                (rs, i) -> new SeriesRange(rs.getString("kind"), rs.getString("prefix"), rs.getInt("n"), rs.getString("first"), rs.getString("last")),
                tenant, s, e, tenant, s, e);

        return new Summary(month, currency, own, invoices, cat[0], cat[1], cat[2], outputTax, rates, cn, ranges);
    }
}

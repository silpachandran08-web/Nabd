package com.nabd.hms.reports.dto;

import java.time.LocalDate;
import java.util.List;

/**
 * ADM-048: revenue for a clinic-day period, grouped by service, doctor or payer type. Amounts are minor units of invoices.total_minor
 * (non-void invoices), so doctor and payer rows sum exactly to the invoice ledger; service rows are line totals plus one adjustments
 * row (tax, bill discount, round-off) so they reconcile too. payerMix is always the payer-type split; insurerMixAvailable is false
 * until an insured invoice exists. rejections stays empty: no claim submission/rejection data exists yet (insurer claims, R4).
 */
public record RevenueResponse(
        LocalDate from,
        LocalDate to,
        String groupBy,
        String currency,
        long totalMinor,
        List<Row> rows,
        List<Row> payerMix,
        boolean insurerMixAvailable,
        List<Rejection> rejections
) {
    public static final String ADJUSTMENTS_KEY = "_adjustments";

    public record Row(String key, String label, long amountMinor, int count) {
    }

    public record Rejection(String insurer, double rejectionRate, List<String> topReasons) {
    }
}

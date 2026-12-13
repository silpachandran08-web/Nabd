package com.nabd.hms.platform.subscriptions;

import com.nabd.hms.organization.dpa.SimplePdf;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * ADM-037 AC4: the GST tax invoice Nabd's entity issues to a clinic for a subscription invoice, rendered locally (no network call, no
 * gateway). The supplier identity, SAC and rate come from configuration; none is hard-coded (decision 123 / REV-CODE-8 list). The
 * invoice amount is taken as the GST-inclusive total (assumption, pending sign-off); CGST + SGST apply when the clinic's GSTIN state
 * equals the supplier's, otherwise IGST (also when the clinic has no GSTIN on file). shortcut: India GST only, Saudi VAT is not built.
 */
final class PlatformTaxInvoice {

    private static final Pattern GSTIN = Pattern.compile("^[0-9]{2}[A-Z0-9]{13}$");

    /** Nabd's entity as the invoice header; rate is a percentage such as 18. */
    record Supplier(String name, String address, String gstin, String sac, BigDecimal ratePercent) {
        boolean configured() {
            return name != null && !name.isBlank() && gstin != null && GSTIN.matcher(gstin).matches()
                    && sac != null && !sac.isBlank() && ratePercent != null && ratePercent.signum() >= 0;
        }
    }

    record Split(long taxableMinor, long cgstMinor, long sgstMinor, long igstMinor) {
    }

    private PlatformTaxInvoice() {
    }

    static Split split(long totalMinor, BigDecimal ratePercent, boolean sameState) {
        BigDecimal hundred = BigDecimal.valueOf(100);
        long taxable = BigDecimal.valueOf(totalMinor).multiply(hundred).divide(hundred.add(ratePercent), 0, RoundingMode.HALF_UP).longValueExact();
        long tax = totalMinor - taxable;
        if (!sameState) return new Split(taxable, 0, 0, tax);
        long cgst = tax / 2;
        return new Split(taxable, cgst, tax - cgst, 0);
    }

    static boolean sameState(String supplierGstin, String clinicGstin) {
        return clinicGstin != null && GSTIN.matcher(clinicGstin.trim().toUpperCase()).matches() && supplierGstin.regionMatches(0, clinicGstin.trim(), 0, 2);
    }

    static byte[] render(Supplier s, OwnerPlanRepository.Invoice inv, String clinicName, String clinicGstin) {
        Split x = split(inv.amountMinor(), s.ratePercent(), sameState(s.gstin(), clinicGstin));
        String rate = s.ratePercent().stripTrailingZeros().toPlainString();
        List<String> l = new ArrayList<>();
        l.add("# Tax invoice");
        l.add(s.name());
        if (s.address() != null && !s.address().isBlank()) l.add(s.address());
        l.add("GSTIN: " + s.gstin());
        l.add("");
        l.add("Invoice number: " + inv.number());
        l.add("Invoice date: " + inv.issuedAt().atZone(java.time.ZoneId.of("Asia/Kolkata")).toLocalDate());
        l.add("Status: " + inv.status());
        l.add("");
        l.add("## Billed to");
        l.add(clinicName);
        l.add(clinicGstin == null || clinicGstin.isBlank() ? "GSTIN: not provided" : "GSTIN: " + clinicGstin.trim());
        l.add("");
        l.add("## Description");
        l.add("Nabd subscription (" + inv.kind() + ") for " + period(inv.periodStart(), inv.periodEnd()) + ", SAC " + s.sac());
        l.add("");
        l.add("Taxable value: " + money(x.taxableMinor(), inv.currency()));
        if (x.igstMinor() > 0 || (x.cgstMinor() == 0 && x.sgstMinor() == 0)) {
            l.add("IGST @ " + rate + "%: " + money(x.igstMinor(), inv.currency()));
        } else {
            BigDecimal half = s.ratePercent().divide(BigDecimal.valueOf(2)).stripTrailingZeros();
            l.add("CGST @ " + half.toPlainString() + "%: " + money(x.cgstMinor(), inv.currency()));
            l.add("SGST @ " + half.toPlainString() + "%: " + money(x.sgstMinor(), inv.currency()));
        }
        l.add("Total inclusive of GST: " + money(inv.amountMinor(), inv.currency()));
        l.add("");
        l.add("This is a computer-generated invoice.");
        return SimplePdf.render(l);
    }

    private static String period(LocalDate a, LocalDate b) {
        return a + " to " + b;
    }

    static String money(long minor, String currency) {
        return currency + " " + BigDecimal.valueOf(minor, 2).toPlainString();
    }
}

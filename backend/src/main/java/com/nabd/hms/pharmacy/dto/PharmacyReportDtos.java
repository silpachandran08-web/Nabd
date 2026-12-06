package com.nabd.hms.pharmacy.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** PHL-030: the owner's pharmacy reports. Money is exact (BigDecimal); a group's totals are the exact sums of its rows. */
public final class PharmacyReportDtos {

    private PharmacyReportDtos() {
    }

    /** One valuation line: an item, a batch or a schedule class. Batch fields are set only when grouped by batch. */
    public record ValuationRow(String key, String label, String batchNo, LocalDate expiryDate, long qtyOnHand, BigDecimal valueAtCost, BigDecimal valueAtMrp) {
    }

    public record Valuation(LocalDate asOf, String groupBy, List<ValuationRow> rows, long qtyOnHand, BigDecimal valueAtCost, BigDecimal valueAtMrp) {
    }

    /** margin = netSales - cogs (returns already netted out); writeOffs is the cost of expired/written-off units, kept apart. */
    public record SalesRow(String key, String label, long qtySold, long returns, BigDecimal netSales, BigDecimal cogs, BigDecimal margin, BigDecimal writeOffs) {
    }

    public record Sales(LocalDate from, LocalDate to, String groupBy, List<SalesRow> rows, SalesRow totals) {
    }

    /** rate = dispensed / signed, null when nothing was signed. */
    public record AttachRow(String doctorId, String doctorName, long signed, long dispensed, BigDecimal rate) {
    }

    public record AttachRate(LocalDate from, LocalDate to, List<AttachRow> rows, AttachRow totals) {
    }
}

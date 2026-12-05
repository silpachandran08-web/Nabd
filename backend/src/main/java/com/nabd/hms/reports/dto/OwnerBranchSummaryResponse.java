package com.nabd.hms.reports.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** PLT-025: one row per branch plus a combined total, all read from the OPS-010 rollups. medianWaitMin is null when no wait was measured. */
public record OwnerBranchSummaryResponse(LocalDate date, String range, LocalDate from, List<Branch> branches, Total total) {

    public record Branch(UUID tenantId, String label, int visits, long revenueMinor, String currency, int noShows, Integer medianWaitMin) {
    }

    /** currency is null and revenueMinor 0 when the branches bill in different currencies (never expected: a brand has one region). */
    public record Total(int visits, long revenueMinor, String currency, int noShows, Integer medianWaitMin) {
    }
}

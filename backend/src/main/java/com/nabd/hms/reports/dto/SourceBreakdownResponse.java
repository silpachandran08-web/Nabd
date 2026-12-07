package com.nabd.hms.reports.dto;

import java.math.BigDecimal;

/** OWN-024: revenue = invoice totals of the visits tagged with this source. untaggedCount is the same
 * report-wide figure on every row (the endpoint returns a bare array, so there is no root to carry it).
 * ADM-053: a 'campaign' row is per link tag (sourceTag), with bookingCount = its bookings in the period; both are null on every other row.
 * visitCount is attendance. */
public record SourceBreakdownResponse(String source, String sourceTag, long visitCount, BigDecimal revenue, long untaggedCount, Long bookingCount) {
}

package com.nabd.hms.engagement.dto;

import java.math.BigDecimal;
import java.util.List;

/** COM-055: recalls due in a month per rule or doctor. conversionPct = booked / due (one decimal); revenueMinor = invoices of the visits the recalls booked. */
public record RecallReportResponse(String month, String groupBy, String currency, List<Row> rows) {

    public record Row(String key, String label, int due, int messaged, int booked, BigDecimal conversionPct, long revenueMinor) {
    }
}

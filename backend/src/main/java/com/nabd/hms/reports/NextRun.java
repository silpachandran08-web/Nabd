package com.nabd.hms.reports;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * ADM-051: when a scheduled report runs next, at the clinic's local time. Weekly runs on dayOfWeek (1 = Monday ... 7 = Sunday);
 * monthly runs on dayOfMonth, or on the month's last day when it is shorter (31 -> 30 April, 28/29 February). Pure: the caller
 * passes the clinic zone and the instant to count from (ClinicClock).
 */
final class NextRun {

    private NextRun() {
    }

    static Instant after(String frequency, LocalTime time, Integer dayOfWeek, Integer dayOfMonth, ZoneId zone, Instant after) {
        LocalDate d = after.atZone(zone).toLocalDate();
        for (int i = 0; i < 64; i++, d = d.plusDays(1)) { // every frequency has a run within 62 days
            boolean runs = switch (frequency) {
                case "daily" -> true;
                case "weekly" -> d.getDayOfWeek().getValue() == dayOfWeek;
                case "monthly" -> d.getDayOfMonth() == Math.min(dayOfMonth, d.lengthOfMonth());
                default -> throw new IllegalArgumentException("frequency");
            };
            Instant at = ZonedDateTime.of(d, time, zone).toInstant(); // a DST gap moves forward, never skips the day
            if (runs && at.isAfter(after)) {
                return at;
            }
        }
        throw new IllegalStateException("no run within 64 days");
    }
}

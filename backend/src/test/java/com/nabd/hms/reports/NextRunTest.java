package com.nabd.hms.reports;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-051: next run at clinic-local time across IST (+05:30), GST (+04:00) and Riyadh (+03:00); months shorter than dayOfMonth. */
class NextRunTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final ZoneId GST = ZoneId.of("Asia/Dubai");
    private static final ZoneId KSA = ZoneId.of("Asia/Riyadh");
    private static final LocalTime T2130 = LocalTime.of(21, 30);

    private static Instant at(String s) {
        return Instant.parse(s);
    }

    @Test
    void dailyAt2130IsLocalTimeInEachZone() {
        Instant from = at("2026-11-30T12:00:00Z");
        assertThat(NextRun.after("daily", T2130, null, null, IST, from)).isEqualTo(at("2026-11-30T16:00:00Z"));
        assertThat(NextRun.after("daily", T2130, null, null, GST, from)).isEqualTo(at("2026-11-30T17:30:00Z"));
        assertThat(NextRun.after("daily", T2130, null, null, KSA, from)).isEqualTo(at("2026-11-30T18:30:00Z"));
        // exactly at the run (or after it) moves to tomorrow; never the same instant twice
        assertThat(NextRun.after("daily", T2130, null, null, IST, at("2026-11-30T16:00:00Z"))).isEqualTo(at("2026-12-01T16:00:00Z"));
        // 23:00 UTC is already the next day in Kolkata (04:30): the run is that day's 21:30
        assertThat(NextRun.after("daily", T2130, null, null, IST, at("2026-11-30T23:00:00Z"))).isEqualTo(at("2026-12-01T16:00:00Z"));
    }

    @Test
    void weeklyRunsOnTheClinicsDayOfWeek() {
        Instant monday = at("2026-11-30T05:00:00Z");
        LocalTime nine = LocalTime.of(9, 0);
        assertThat(NextRun.after("weekly", nine, 5, null, KSA, monday)).isEqualTo(at("2026-12-04T06:00:00Z"));
        assertThat(NextRun.after("weekly", nine, 5, null, GST, monday)).isEqualTo(at("2026-12-04T05:00:00Z"));
        assertThat(NextRun.after("weekly", nine, 5, null, IST, monday)).isEqualTo(at("2026-12-04T03:30:00Z"));
        // Monday 09:00 in Kolkata is 03:30 UTC, already past at 05:00 UTC: next Monday
        assertThat(NextRun.after("weekly", nine, 1, null, IST, monday)).isEqualTo(at("2026-12-07T03:30:00Z"));
        // Sunday (7) late evening UTC is already Monday in Dubai: the Sunday run is six days on
        assertThat(NextRun.after("weekly", nine, 7, null, GST, at("2026-12-06T21:00:00Z"))).isEqualTo(at("2026-12-13T05:00:00Z"));
    }

    @Test
    void monthlyDays29To31FallOnTheLastDayOfShortMonths() {
        LocalTime t = LocalTime.of(8, 0);
        // February 2027 (28 days)
        assertThat(NextRun.after("monthly", t, null, 29, GST, at("2027-02-01T00:00:00Z"))).isEqualTo(at("2027-02-28T04:00:00Z"));
        assertThat(NextRun.after("monthly", t, null, 30, KSA, at("2027-02-01T00:00:00Z"))).isEqualTo(at("2027-02-28T05:00:00Z"));
        assertThat(NextRun.after("monthly", t, null, 31, IST, at("2027-02-01T00:00:00Z"))).isEqualTo(at("2027-02-28T02:30:00Z"));
        // February 2028 (leap, 29 days)
        assertThat(NextRun.after("monthly", t, null, 29, IST, at("2028-02-01T00:00:00Z"))).isEqualTo(at("2028-02-29T02:30:00Z"));
        assertThat(NextRun.after("monthly", t, null, 31, GST, at("2028-02-01T00:00:00Z"))).isEqualTo(at("2028-02-29T04:00:00Z"));
        // April (30 days), then back to the 31st in May
        assertThat(NextRun.after("monthly", t, null, 31, KSA, at("2027-04-01T00:00:00Z"))).isEqualTo(at("2027-04-30T05:00:00Z"));
        assertThat(NextRun.after("monthly", t, null, 31, KSA, at("2027-04-30T05:00:00Z"))).isEqualTo(at("2027-05-31T05:00:00Z"));
        // after the clamped run in February, March runs on the 31st
        assertThat(NextRun.after("monthly", t, null, 31, IST, at("2027-02-28T02:30:00Z"))).isEqualTo(at("2027-03-31T02:30:00Z"));
        // an ordinary day just past: next month
        assertThat(NextRun.after("monthly", t, null, 15, GST, at("2027-01-15T05:00:00Z"))).isEqualTo(at("2027-02-15T04:00:00Z"));
    }
}

package com.nabd.hms.specialty;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * CLN-056: pregnancy date maths and the versioned ANC content. Pure functions on clinic-calendar dates (the caller passes the clinic's "today",
 * never the server's). EDD by LMP is Naegele's rule with the cycle-length correction: LMP + 280 days + (cycle days - 28).
 */
final class PregnancyMath {

    static final int TERM_DAYS = 280;
    static final int STANDARD_CYCLE = 28;
    /** The spec's rule: in the first trimester a dating-scan EDD more than 7 days from the LMP EDD becomes the suggested working EDD. */
    static final int SCAN_DIFFERENCE_DAYS = 7;
    /** First trimester = gestational age below 14 weeks 0 days by LMP. */
    static final int FIRST_TRIMESTER_END_DAYS = 14 * 7;
    /** An ANC item is listed as overdue once its window ended at least this many days ago (spec: "overdue by 7 days"). */
    static final int OVERDUE_DAYS = 7;

    /** One visit of a market's ANC schedule: the window in completed weeks of gestation, to inclusive of the 0th day of {@code toWeeks}. */
    record AncVisit(String code, int fromWeeks, int toWeeks) {
    }

    /**
     * Versioned ANC content per market. India: the MoHFW minimum of four visits. DRAFT, awaiting the clinical lead's sign-off (DECISIONS_PENDING).
     * No other market has content yet: a clinic there gets no generated items rather than a guessed schedule.
     */
    static final String IN_VERSION = "IN-MOHFW-4V-v1-draft";
    private static final List<AncVisit> IN_SCHEDULE = List.of(
            new AncVisit("ANC1", 0, 12), new AncVisit("ANC2", 14, 26), new AncVisit("ANC3", 28, 34), new AncVisit("ANC4", 36, 40));

    private static final java.util.Map<String, String> VERSIONS = java.util.Map.of("IN", IN_VERSION);
    private static final java.util.Map<String, List<AncVisit>> SCHEDULES = java.util.Map.of("IN", IN_SCHEDULE);

    static String scheduleVersion(String region) {
        return VERSIONS.get(region);
    }

    static List<AncVisit> schedule(String region) {
        return SCHEDULES.getOrDefault(region, List.of());
    }

    private PregnancyMath() {
    }

    static LocalDate eddByLmp(LocalDate lmp, int cycleDays) {
        return lmp.plusDays(TERM_DAYS + (cycleDays - STANDARD_CYCLE));
    }

    /** The date a 280-day pregnancy ending on {@code edd} began: the origin of the ANC windows. */
    static LocalDate origin(LocalDate edd) {
        return edd.minusDays(TERM_DAYS);
    }

    /** Gestational age in days on {@code today} for a pregnancy due on {@code workingEdd}. */
    static int gaDays(LocalDate workingEdd, LocalDate today) {
        return TERM_DAYS - (int) ChronoUnit.DAYS.between(today, workingEdd);
    }

    /** True when the scan EDD should become the working EDD: first trimester by LMP and more than 7 days apart. */
    static boolean scanReplacesLmp(LocalDate eddLmp, LocalDate scanEdd, int gaDaysByLmp) {
        return scanEdd != null && gaDaysByLmp < FIRST_TRIMESTER_END_DAYS
                && Math.abs(ChronoUnit.DAYS.between(eddLmp, scanEdd)) > SCAN_DIFFERENCE_DAYS;
    }

    static LocalDate windowStart(LocalDate workingEdd, AncVisit v) {
        return origin(workingEdd).plusDays(v.fromWeeks() * 7L);
    }

    static LocalDate windowEnd(LocalDate workingEdd, AncVisit v) {
        return origin(workingEdd).plusDays(v.toWeeks() * 7L);
    }
}

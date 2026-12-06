package com.nabd.hms.common;

import java.time.LocalDate;
import java.time.chrono.HijrahChronology;
import java.time.chrono.HijrahDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * ADM-029: dual Gregorian + Hijri dates for invoices, package messages and the dashboard. Hijri is Umm al-Qura
 * (the JDK's Hijrah calendar), deterministic and table-driven. A month that is fixed by moon sighting rather than the
 * table can differ by one day from what a clinic prints locally; the screen says so.
 */
public final class HijriDates {

    private HijriDates() {
    }

    /** "7 Jumada I 1448 AH" (en) or the Arabic form (ar). */
    public static String hijri(LocalDate date, Locale locale) {
        return DateTimeFormatter.ofPattern("d MMMM y G", locale).withChronology(HijrahChronology.INSTANCE).format(HijrahDate.from(date));
    }

    /** "21 Jun 2026 (7 Jumada I 1448 AH)" with Hijri on, the plain Gregorian date otherwise. */
    public static String dual(LocalDate date, boolean showHijri, Locale locale) {
        String greg = DateTimeFormatter.ofPattern("d MMM yyyy", locale).format(date);
        return showHijri ? greg + " (" + hijri(date, locale) + ")" : greg;
    }
}

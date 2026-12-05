package com.nabd.control.onboarding;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Set;

/**
 * COM-018: working days per region. Weekend is Fri-Sat in Saudi Arabia and the Gulf, Sat-Sun elsewhere (India).
 * shortcut: no public-holiday list (the dates are a product decision, DECISIONS_PENDING); add them here when they are decided.
 */
public final class BusinessCalendar {

    private BusinessCalendar() {
    }

    public static boolean working(String region, LocalDate d) {
        Set<DayOfWeek> weekend = switch (region.toLowerCase(Locale.ROOT)) {
            case "sa", "ksa", "ae" -> Set.of(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY);
            default -> Set.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
        };
        return !weekend.contains(d.getDayOfWeek());
    }

    /** The date n working days after start (start itself is not counted). */
    public static LocalDate addBusinessDays(String region, LocalDate start, int n) {
        LocalDate d = start;
        for (int left = n; left > 0; ) {
            d = d.plusDays(1);
            if (working(region, d)) left--;
        }
        return d;
    }

    /** Working days in (from, to]; 0 when to is not after from. */
    public static int businessDaysBetween(String region, LocalDate from, LocalDate to) {
        int n = 0;
        for (LocalDate d = from.plusDays(1); !d.isAfter(to); d = d.plusDays(1)) {
            if (working(region, d)) n++;
        }
        return n;
    }
}

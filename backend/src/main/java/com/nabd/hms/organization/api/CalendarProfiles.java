package com.nabd.hms.organization.api;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * ADM-029: the clinic's calendar profile (weekend, Friday break, Hijri display) for the modules that schedule or print dates.
 * Read live inside the caller's tenant transaction, so a change reaches slot generation on the next request.
 */
public interface CalendarProfiles {

    /** The clinic's weekend; empty when the clinic never set a profile (nothing is closed on weekdays then). */
    Set<DayOfWeek> weekend(UUID tenantId);

    /** Whether the clinic shows the Hijri date beside the Gregorian one (false when it never set a profile). */
    boolean showHijri(UUID tenantId);

    /** The Friday (Jumu'ah) break as [from, to), or empty. */
    Optional<LocalTime[]> fridayBreak(UUID tenantId);

    /** A date for a message or print: Gregorian, plus Hijri when the clinic shows it; language "ar" gives the Arabic form (null = English). */
    String format(UUID tenantId, LocalDate date, String language);

    /** Provisioning: gives a new clinic its region's weekend, Friday break and Hijri default; an existing profile is left alone. Runs in the new clinic's transaction. */
    void seedDefaults(UUID tenantId, String region);

    /** Provisioning compensation: removes the clinic's profile before its tenant row (FK). No-op when none exists. */
    void deleteFor(UUID tenantId);

    default boolean isWeekend(UUID tenantId, LocalDate date) {
        return weekend(tenantId).contains(date.getDayOfWeek());
    }
}

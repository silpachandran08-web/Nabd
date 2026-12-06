package com.nabd.hms.platform.maintenance;

import com.nabd.hms.common.ApiException;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;

/**
 * PLT-060 (FRD NFR-16): planned maintenance happens at night with 24 h notice. Pure rules, checked once per affected clinic in its
 * own time zone: the window starts at or after the market's hour (India 22:00, Saudi Arabia / UAE / Qatar 23:00), ends by 06:00 the
 * next morning, and is scheduled at least 24 h ahead. Not enforced: the "Sun-Thu work week" the story mentions (DECISIONS_PENDING).
 * shortcut: the start hours live here, not in the regions table; move them to region config when a market needs to change them
 * without a deploy.
 */
final class MaintenanceRules {

    static final Duration NOTICE = Duration.ofHours(24);
    static final Duration STAFF_BANNER = Duration.ofHours(1);
    static final LocalTime LATEST_END = LocalTime.of(6, 0);
    private static final LocalTime GCC_START = LocalTime.of(23, 0);
    static final Map<String, LocalTime> EARLIEST_START = Map.of(
            "IN", LocalTime.of(22, 0), "SA", GCC_START, "AE", GCC_START, "QA", GCC_START);

    private MaintenanceRules() {
    }

    /** @throws ApiException 422 WINDOW_OUTSIDE_ALLOWED_HOURS or NOTICE_TOO_SHORT for a clinic of this region and zone */
    static void validate(String region, ZoneId zone, Instant startsAt, Instant endsAt, Instant now) {
        LocalTime earliest = EARLIEST_START.get(region);
        if (earliest == null) {
            throw outside("No maintenance hours are defined for region " + region + ".");
        }
        ZonedDateTime start = startsAt.atZone(zone);
        ZonedDateTime end = endsAt.atZone(zone);
        LocalDate day = start.toLocalDate();
        ZonedDateTime latestEnd = day.plusDays(1).atTime(LATEST_END).atZone(zone);
        if (start.toLocalTime().isBefore(earliest)) {
            throw outside("A window for a clinic in " + region + " (" + zone + ") must start at " + earliest + " or later, local time.");
        }
        if (!endsAt.isAfter(startsAt) || end.isAfter(latestEnd)) {
            throw outside("A window must end after it starts and by 06:00 local time the next morning (" + zone + ").");
        }
        if (Duration.between(now, startsAt).compareTo(NOTICE) < 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "notice-too-short", "NOTICE_TOO_SHORT",
                    "A maintenance window needs at least 24 hours' notice.");
        }
    }

    private static ApiException outside(String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "window-outside-allowed-hours", "WINDOW_OUTSIDE_ALLOWED_HOURS", detail);
    }
}

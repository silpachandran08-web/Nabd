package com.nabd.hms.platform.maintenance;

import com.nabd.hms.common.ApiException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PLT-060: the per-market night hours and the 24 h notice, with a fixed "now". */
class MaintenanceRulesTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final ZoneId RIYADH = ZoneId.of("Asia/Riyadh");
    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");

    private static Instant at(ZoneId zone, String localDateTime) {
        return ZonedDateTime.of(java.time.LocalDateTime.parse(localDateTime), zone).toInstant();
    }

    private static void validate(String region, ZoneId zone, String start, String end) {
        MaintenanceRules.validate(region, zone, at(zone, start), at(zone, end), NOW);
    }

    private static String title(Runnable r) {
        return assertThatThrownBy(r::run).isInstanceOf(ApiException.class).actual() instanceof ApiException e ? e.title() + " " + e.status().value() : "";
    }

    @Test
    void indiaStartBefore2200IstIsRefused() {
        assertThat(title(() -> validate("IN", IST, "2026-12-10T21:30", "2026-12-11T03:00"))).isEqualTo("WINDOW_OUTSIDE_ALLOWED_HOURS 422");
    }

    @Test
    void indiaStartAt2200IsAllowedAndEndAt0600IsTheLimit() {
        assertThatCode(() -> validate("IN", IST, "2026-12-10T22:00", "2026-12-11T06:00")).doesNotThrowAnyException();
        assertThat(title(() -> validate("IN", IST, "2026-12-10T22:00", "2026-12-11T06:01"))).startsWith("WINDOW_OUTSIDE_ALLOWED_HOURS");
    }

    @Test
    void saudiStartIsFrom2300RiyadhTime() {
        assertThat(title(() -> validate("SA", RIYADH, "2026-12-10T22:59", "2026-12-11T03:00"))).startsWith("WINDOW_OUTSIDE_ALLOWED_HOURS");
        assertThatCode(() -> validate("SA", RIYADH, "2026-12-10T23:00", "2026-12-11T05:00")).doesNotThrowAnyException();
        // 22:30 IST is fine for India but, read in Riyadh, the same instant is 20:00: the clinic's own zone decides
        Instant start = at(IST, "2026-12-10T22:30");
        assertThat(title(() -> MaintenanceRules.validate("SA", RIYADH, start, start.plusSeconds(3600), NOW))).startsWith("WINDOW_OUTSIDE_ALLOWED_HOURS");
    }

    @Test
    void endBeforeStartIsRefused() {
        assertThat(title(() -> validate("IN", IST, "2026-12-10T23:00", "2026-12-10T22:30"))).startsWith("WINDOW_OUTSIDE_ALLOWED_HOURS");
    }

    @Test
    void lessThan24HoursNoticeIsRefusedAndExactly24HoursIsAllowed() {
        Instant start = at(IST, "2026-12-10T22:30");
        Instant end = start.plusSeconds(3600);
        assertThat(title(() -> MaintenanceRules.validate("IN", IST, start, end, start.minusSeconds(20 * 3600)))).isEqualTo("NOTICE_TOO_SHORT 422");
        assertThatCode(() -> MaintenanceRules.validate("IN", IST, start, end, start.minusSeconds(24 * 3600))).doesNotThrowAnyException();
    }

    @Test
    void unknownRegionHasNoHours() {
        assertThat(title(() -> validate("US", IST, "2026-12-10T23:00", "2026-12-11T01:00"))).startsWith("WINDOW_OUTSIDE_ALLOWED_HOURS");
    }
}

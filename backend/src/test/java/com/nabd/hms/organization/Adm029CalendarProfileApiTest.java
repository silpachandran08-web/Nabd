package com.nabd.hms.organization;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.organization.api.CalendarProfiles;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-029: the clinic's weekend, Friday break and Hijri display: defaults per region, slots follow at once, one event per change, no cross-tenant read. */
@SuppressWarnings({"rawtypes", "unchecked"})
class Adm029CalendarProfileApiTest extends ApiTestBase {

    @Autowired ClinicClock clock;
    @Autowired CalendarProfiles profiles;

    private record Fx(SeededTenant tenant, SeededStaff doctor, String token, ZoneId zone) {
    }

    private Fx fixture(String region) {
        SeededTenant t = seedTenant();
        if (!"IN".equals(region)) { // seedTenant is an IN clinic and a region is immutable by trigger: as superuser, move the fresh clinic before anything reads it
            var su = new org.springframework.jdbc.core.JdbcTemplate(superuserDataSource());
            su.execute("ALTER TABLE tenants DISABLE TRIGGER USER");
            try {
                su.update("UPDATE tenants SET region_code = ?, region = ? WHERE id = ?", region, region, t.id());
            } finally {
                su.execute("ALTER TABLE tenants ENABLE TRIGGER USER");
            }
        }
        String tag = UUID.randomUUID().toString().substring(0, 6);
        SeededStaff doc = seedStaff(t, seedFullAccessRole(t.id()), "c" + tag + "@a.com", "+9196" + (10000000 + (int) (Math.random() * 8999999)), false);
        String token = loginAndGetAccessToken(doc);
        for (int d = 0; d < 7; d++) {
            exchange("/v1/doctors/" + doc.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                    "dayOfWeek", d, "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
        }
        return new Fx(t, doc, token, clock.zone(t.id()));
    }

    private Map get(Fx f) {
        return exchange("/v1/setup/calendar/profile", HttpMethod.GET, authed(f.token), Map.class).getBody();
    }

    private ResponseEntity<Map> put(Fx f, Map<String, Object> body) {
        return exchange("/v1/setup/calendar/profile", HttpMethod.PUT, authedJsonBody(f.token, body), Map.class);
    }

    private List<Instant> slots(Fx f, LocalDate d) {
        List<String> raw = exchange("/v1/doctors/" + f.doctor.id() + "/availability?date=" + d, HttpMethod.GET, authed(f.token), List.class).getBody();
        return raw.stream().map(Instant::parse).toList();
    }

    private int events(Fx f) {
        return inTenantTx(f.tenant.id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'organization.calendar.changed.v1'", Integer.class));
    }

    private LocalDate next(Fx f, DayOfWeek dow) {
        LocalDate d = clock.today(f.tenant.id()).plusDays(2);
        while (d.getDayOfWeek() != dow) d = d.plusDays(1);
        return d;
    }

    @Test
    void ksaTenantDefaultsToFridaySaturdayWithHijriOnAndProvisioningWritesTheRow() {
        Fx f = fixture("SA");
        Map before = get(f);
        assertThat(before.get("saved")).isEqualTo(false);
        assertThat((List) before.get("weekendDays")).containsExactly("friday", "saturday");
        assertThat(before.get("showHijri")).isEqualTo(true);
        assertThat((Map) before.get("fridayBreak")).containsEntry("from", "11:30").containsEntry("to", "13:30");
        assertThat(inTenantTx(f.tenant.id(), () -> profiles.weekend(f.tenant.id()))).isEmpty(); // no row yet: slots unchanged

        inTenantTx(f.tenant.id(), () -> profiles.seedDefaults(f.tenant.id(), "SA")); // what provisioning's seed_masters does
        Map after = get(f);
        assertThat(after.get("saved")).isEqualTo(true);
        assertThat((List) after.get("weekendDays")).containsExactly("friday", "saturday");
        assertThat(slots(f, next(f, DayOfWeek.FRIDAY))).isEmpty();
        assertThat(slots(f, next(f, DayOfWeek.SUNDAY))).isNotEmpty();
        inTenantTx(f.tenant.id(), () -> profiles.seedDefaults(f.tenant.id(), "SA")); // seeding twice leaves the row alone
        assertThat(get(f).get("profileVersion")).isEqualTo(after.get("profileVersion"));
    }

    @Test
    void changingTheWeekendStopsSlotsAtOnceAndPublishesOneEventPerChange() {
        Fx f = fixture("IN");
        LocalDate sat = next(f, DayOfWeek.SATURDAY);
        assertThat(slots(f, sat)).isNotEmpty();
        int e0 = events(f);
        Map<String, Object> body = Map.of("weekendDays", List.of("Saturday", "SUNDAY"), "showHijri", false);
        ResponseEntity<Map> r = put(f, body);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List) r.getBody().get("weekendDays")).containsExactly("saturday", "sunday");
        assertThat(slots(f, sat)).isEmpty();
        assertThat(events(f)).isEqualTo(e0 + 1);
        // idempotent: the same profile again changes nothing and publishes nothing
        assertThat(put(f, body).getBody().get("profileVersion")).isEqualTo(r.getBody().get("profileVersion"));
        assertThat(events(f)).isEqualTo(e0 + 1);
        // moving the weekend frees the old day
        put(f, Map.of("weekendDays", List.of("friday"), "showHijri", false));
        assertThat(slots(f, sat)).isNotEmpty();
        assertThat(slots(f, next(f, DayOfWeek.FRIDAY))).isEmpty();
        assertThat(events(f)).isEqualTo(e0 + 2);
        assertThat(inTenantTx(f.tenant.id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'calendar.profile_set'", Integer.class))).isEqualTo(2);
    }

    @Test
    void fridayBreakHidesTheJumuahSlots() {
        Fx f = fixture("IN");
        LocalDate fri = next(f, DayOfWeek.FRIDAY);
        int all = slots(f, fri).size();
        put(f, Map.of("weekendDays", List.of(), "fridayBreak", Map.of("from", "11:30", "to", "13:30"), "showHijri", true));
        List<Instant> after = slots(f, fri);
        assertThat(after).hasSize(all - 8); // 2 hours of 15-minute slots
        assertThat(after).noneMatch(s -> {
            LocalTime t = s.atZone(f.zone).toLocalTime();
            return !t.isBefore(LocalTime.of(11, 30)) && t.isBefore(LocalTime.of(13, 30));
        });
        assertThat(slots(f, next(f, DayOfWeek.MONDAY))).hasSize(all);
    }

    @Test
    void invalidProfilesAreRejected() {
        Fx f = fixture("IN");
        assertThat(put(f, Map.of("weekendDays", List.of("monday", "tuesday", "wednesday", "thursday"), "showHijri", false)).getStatusCode().is4xxClientError()).isTrue();
        assertThat(put(f, Map.of("weekendDays", List.of("someday"), "showHijri", false)).getStatusCode().is4xxClientError()).isTrue();
        assertThat(put(f, Map.of("weekendDays", List.of("friday"), "showHijri", false, "fridayBreak", Map.of("from", "13:30", "to", "11:30"))).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(put(f, Map.of("weekendDays", List.of("friday"))).getStatusCode().is4xxClientError()).isTrue();
        assertThat(get(f).get("saved")).isEqualTo(false);
    }

    @Test
    void aRoleWithoutSetupEditCannotChangeAndAnotherClinicNeverSeesIt() {
        Fx f = fixture("IN");
        put(f, Map.of("weekendDays", List.of("saturday"), "showHijri", false));
        UUID viewer = seedRole(f.tenant.id(), "NoSetup", false, new com.nabd.hms.common.ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff s = seedStaff(f.tenant, viewer, "v" + UUID.randomUUID().toString().substring(0, 6) + "@a.com", "+9196" + (10000000 + (int) (Math.random() * 8999999)), false);
        String tok = loginAndGetAccessToken(s);
        assertThat(exchange("/v1/setup/calendar/profile", HttpMethod.PUT, authedJsonBody(tok, Map.of("weekendDays", List.of(), "showHijri", false)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/setup/calendar/profile", HttpMethod.GET, authed(tok), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        Fx other = fixture("IN");
        assertThat(get(other).get("saved")).isEqualTo(false);
        assertThat(inTenantTx(other.tenant.id(), () -> jdbc.queryForObject("SELECT count(*) FROM calendar_profiles", Integer.class))).isZero();
    }

    @Test
    void datesForMessagesShowBothCalendarsInEnglishAndArabicWhenHijriIsOn() {
        Fx f = fixture("IN");
        LocalDate d = LocalDate.of(2026, 6, 21);
        assertThat(inTenantTx(f.tenant.id(), () -> profiles.format(f.tenant.id(), d, "en"))).isEqualTo("21 Jun 2026");
        put(f, Map.of("weekendDays", List.of(), "showHijri", true));
        assertThat(inTenantTx(f.tenant.id(), () -> profiles.format(f.tenant.id(), d, null))).isEqualTo("21 Jun 2026 (6 Muharram 1448 AH)");
        String ar = inTenantTx(f.tenant.id(), () -> profiles.format(f.tenant.id(), d, "ar"));
        assertThat(ar).contains("1448").contains("محرم");
        assertThat(ar).isNotEqualTo("21 Jun 2026 (6 Muharram 1448 AH)");
        assertThat(Locale.ENGLISH.getLanguage()).isEqualTo("en");
    }
}

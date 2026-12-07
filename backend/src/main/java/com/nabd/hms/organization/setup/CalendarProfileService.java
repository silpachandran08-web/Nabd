package com.nabd.hms.organization.setup;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.HijriDates;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.organization.api.CalendarProfiles;
import com.nabd.hms.organization.setup.dto.CalendarProfileRequest;
import com.nabd.hms.organization.setup.dto.CalendarProfileResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * ADM-029: the clinic's weekend, Friday (Jumu'ah) break and Hijri display. The weekend is read live by slot generation (no cache),
 * so a change applies on the next request; every real change publishes organization.calendar.changed.v1. No row = region defaults.
 */
@Service
public class CalendarProfileService implements CalendarProfiles {

    private final CalendarProfileRepository repo;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;

    CalendarProfileService(CalendarProfileRepository repo, TenantContext tenantContext, ClinicClock clock, EventPublisher events, AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional(readOnly = true)
    public CalendarProfileResponse get() {
        UUID tenantId = tenantContext.current();
        Optional<CalendarProfileRepository.Row> saved = repo.find(tenantId);
        return response(saved.orElseGet(() -> repo.regionDefault(clock.region(tenantId))), saved.isPresent());
    }

    @Transactional
    public CalendarProfileResponse put(UUID callerStaffId, CalendarProfileRequest req) {
        UUID tenantId = tenantContext.current();
        List<String> days = req.weekendDays().stream().map(d -> d.toLowerCase(Locale.ROOT)).distinct().sorted(CalendarProfileService::byWeek).toList();
        String from = req.fridayBreak() == null ? null : req.fridayBreak().from();
        String to = req.fridayBreak() == null ? null : req.fridayBreak().to();
        if (from != null && LocalTime.parse(from).compareTo(LocalTime.parse(to)) >= 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "out-of-range", "Out of range", "The Friday break must start before it ends.");
        }
        boolean same = repo.find(tenantId).filter(r -> r.weekendDays().equals(days) && r.showHijri() == req.showHijri()
                && java.util.Objects.equals(r.breakFrom(), from) && java.util.Objects.equals(r.breakTo(), to)).isPresent();
        if (same) {
            return get(); // idempotent: the same profile again changes nothing and publishes nothing
        }
        int version = repo.put(tenantId, days, from, to, req.showHijri());
        events.publish(tenantId, DomainEventType.CALENDAR_CHANGED, tenantId, Map.of("weekendDays", days, "profileVersion", version));
        var actor = actors.findActor(tenantId, callerStaffId).orElseThrow();
        audit.record(tenantId, "staff", callerStaffId, actor.name(), actor.role(), null, "calendar.profile_set", "clinic_calendar", tenantId, null,
                Map.of("weekendDays", days, "showHijri", req.showHijri(), "profileVersion", version));
        return get();
    }

    @Override
    @Transactional(readOnly = true)
    public Set<DayOfWeek> weekend(UUID tenantId) {
        Set<DayOfWeek> out = EnumSet.noneOf(DayOfWeek.class);
        repo.find(tenantId).ifPresent(r -> r.weekendDays().forEach(d -> out.add(DayOfWeek.valueOf(d.toUpperCase(Locale.ROOT)))));
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public boolean showHijri(UUID tenantId) {
        return repo.find(tenantId).map(CalendarProfileRepository.Row::showHijri).orElse(false);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<LocalTime[]> fridayBreak(UUID tenantId) {
        return repo.find(tenantId).filter(r -> r.breakFrom() != null)
                .map(r -> new LocalTime[] {LocalTime.parse(r.breakFrom()), LocalTime.parse(r.breakTo())});
    }

    @Override
    @Transactional(readOnly = true)
    public String format(UUID tenantId, LocalDate date, String language) {
        return HijriDates.dual(date, showHijri(tenantId), "ar".equals(language) ? Locale.forLanguageTag("ar") : Locale.ENGLISH);
    }

    @Override
    @Transactional
    public void seedDefaults(UUID tenantId, String region) {
        repo.seed(tenantId, repo.regionDefault(region));
    }

    @Override
    @Transactional
    public void deleteFor(UUID tenantId) {
        repo.delete(tenantId);
    }

    private static int byWeek(String a, String b) {
        return DayOfWeek.valueOf(a.toUpperCase(Locale.ROOT)).compareTo(DayOfWeek.valueOf(b.toUpperCase(Locale.ROOT)));
    }

    private static CalendarProfileResponse response(CalendarProfileRepository.Row r, boolean saved) {
        return new CalendarProfileResponse(r.weekendDays(), r.breakFrom() == null ? null : new CalendarProfileResponse.FridayBreak(r.breakFrom(), r.breakTo()),
                r.showHijri(), r.hijriVariant(), r.version(), saved);
    }
}

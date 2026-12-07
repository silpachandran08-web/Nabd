package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.InternalCaller;
import com.nabd.hms.iam.api.StaffLicenceSync;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * ACC-049/051: the Edge's read of what an OPTED-IN clinic publishes in the aggregator: clinic name, coordinates (if the clinic set them),
 * its bookable doctors with primary specialty, spoken languages and a coarse wait. Public (class F) fields only; a clinic that is not
 * listed gets {@code listed:false} and nothing else, so the Edge removes it.
 */
@RestController
class InternalAggregatorProfileController {

    @Schema(name = "InternalAggregatorDoctor")
    record Doctor(UUID doctorId, String name, String specialty, List<String> languages, Integer waitMinutes) {
    }

    @Schema(name = "InternalAggregatorProfile")
    record Profile(boolean listed, String clinicName, String timeZone, Double latitude, Double longitude, List<Doctor> doctors, String bookingSlug) {
    }

    private final TenantScope tenantScope;
    private final JdbcTemplate jdbc;
    private final SlotTypeRepository directory;
    private final EtaService eta;
    private final ClinicClock clock;
    private final StaffLicenceSync staffSync;

    InternalAggregatorProfileController(TenantScope tenantScope, JdbcTemplate jdbc, SlotTypeRepository directory, EtaService eta, ClinicClock clock, StaffLicenceSync staffSync) {
        this.tenantScope = tenantScope;
        this.jdbc = jdbc;
        this.directory = directory;
        this.eta = eta;
        this.clock = clock;
        this.staffSync = staffSync;
    }

    @GetMapping("/internal/v1/tenants/{tid}/aggregator-profile")
    Profile profile(@PathVariable UUID tid) {
        if (!InternalCaller.current().mayAct(tid)) throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        return tenantScope.run(tid, () -> {
            var t = jdbc.queryForMap("SELECT name, aggregator_listed FROM tenants WHERE id = ?", tid);
            if (!Boolean.TRUE.equals(t.get("aggregator_listed"))) {
                return new Profile(false, null, null, null, null, List.of(), null);
            }
            var geo = jdbc.query("SELECT latitude, longitude FROM tenant_messaging_settings WHERE tenant_id = ?",
                    (rs, i) -> new Double[] {rs.getBigDecimal(1) == null ? null : rs.getBigDecimal(1).doubleValue(), rs.getBigDecimal(2) == null ? null : rs.getBigDecimal(2).doubleValue()}, tid)
                    .stream().findFirst().orElse(new Double[] {null, null});
            var hidden = staffSync.hiddenFromOnlineBooking(); // ADM-032: a lapsed licence is not offered in the aggregator either
            var today = clock.clinicDate(tid);
            Instant now = clock.now();
            var doctors = directory.doctors(tid, null, null, null).stream().filter(d -> !hidden.contains(d.id())).map(d ->
                    new Doctor(d.id(), d.displayName(), d.specialty(), d.languages(), waitMinutes(d.id(), today, now))).toList();
            // ACC-050: the published booking page (ACC-047) a search result books on; null = the clinic has none, so the result is not bookable online.
            String bookingSlug = jdbc.query("SELECT slug FROM branded_sites WHERE tenant_id = ? AND status = 'published'", (rs, i) -> rs.getString(1), tid).stream().findFirst().orElse(null);
            return new Profile(true, (String) t.get("name"), clock.zone(tid).getId(), geo[0], geo[1], doctors, bookingSlug);
        });
    }

    /** The ETA engine's estimate for a newcomer today, in whole minutes; null when there is none (the Edge then shows no wait). */
    private Integer waitMinutes(UUID doctorId, java.time.LocalDate today, Instant now) {
        Instant p50 = eta.day(doctorId, today).newcomerP50();
        return p50 == null ? null : (int) Math.max(0, java.time.Duration.between(now, p50).toMinutes());
    }
}

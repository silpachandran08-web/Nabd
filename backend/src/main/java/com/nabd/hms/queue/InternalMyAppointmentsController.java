package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.InternalCaller;
import com.nabd.hms.iam.api.ServiceIdentity;
import com.nabd.hms.patient.api.PatientRefs;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * ACC-048: the bookings of the household behind a verified phone (self and dependants) for the patient web app. Same ownership rule as
 * ACC-044 status: only the phone hash's own household, so another patient's appointment can never be listed.
 * shortcut: one page of at most 50 per member and scope (no cursor yet), upgrade when a household has more than 50 past visits.
 */
@RestController
class InternalMyAppointmentsController {

    @Schema(name = "InternalMyAppointment")
    public record Item(UUID appointmentId, String patientRef, String firstName, UUID doctorId, Instant startTime, String status) {
    }

    @Schema(name = "InternalMyAppointmentList")
    public record Items(List<Item> items, String nextCursor) {
    }

    private static final int PER_MEMBER = 50;

    private final TenantScope tenantScope;
    private final PatientRefs refs;
    private final AppointmentRepository appointments;
    private final ClinicClock clock;

    InternalMyAppointmentsController(TenantScope tenantScope, PatientRefs refs, AppointmentRepository appointments, ClinicClock clock) {
        this.tenantScope = tenantScope;
        this.refs = refs;
        this.appointments = appointments;
        this.clock = clock;
    }

    @GetMapping("/internal/v1/tenants/{tid}/my-appointments/{phoneHash}")
    Items list(@PathVariable UUID tid, @PathVariable String phoneHash, @RequestParam(defaultValue = "upcoming") String scope) {
        ServiceIdentity edge = InternalCaller.current();
        if (!edge.mayAct(tid)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        }
        if (!phoneHash.matches("[0-9a-f]{64}") || !List.of("upcoming", "past").contains(scope)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "phoneHash must be 64 lowercase hex characters and scope upcoming or past.");
        }
        boolean upcoming = scope.equals("upcoming");
        Instant now = clock.now();
        Instant from = upcoming ? now : now.minus(5 * 366, ChronoUnit.DAYS);
        Instant to = upcoming ? now.plus(2 * 366, ChronoUnit.DAYS) : now;
        return tenantScope.run(tid, () -> {
            List<Item> out = new ArrayList<>();
            for (PatientRefs.HouseholdMember m : refs.household(phoneHash)) {
                UUID patientId = refs.patientIdFor(m.patientRef()).orElse(null);
                if (patientId == null) continue;
                for (var a : appointments.listPage(tid, null, patientId, from, to, PER_MEMBER, null, null)) {
                    out.add(new Item(a.id(), m.patientRef(), m.firstName(), a.doctorId(), a.startTime(), a.status()));
                }
            }
            Comparator<Item> byStart = Comparator.comparing(Item::startTime);
            out.sort(upcoming ? byStart : byStart.reversed());
            return new Items(out, null);
        });
    }
}

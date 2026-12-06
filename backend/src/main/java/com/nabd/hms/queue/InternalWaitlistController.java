package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.InternalCaller;
import com.nabd.hms.iam.api.ServiceIdentity;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

/**
 * ACC-027: the Patient Access Edge joins a patient to the waitlist from the WhatsApp chat and takes or declines a freed-slot offer on the
 * patient's behalf. The patient is named by the opaque patientRef (ACC-038); the Edge never sees a patient id. aud=internal service token,
 * tenant in the path, Idempotency-Key on every POST.
 */
@RestController
class InternalWaitlistController {

    @Schema(name = "ChatWaitlistJoinRequest")
    record JoinRequest(@NotBlank @Size(max = 64) String patientRef, UUID doctorId, @Size(max = 64) String specialtyCode,
                       @NotNull LocalDate date, LocalTime windowStart, LocalTime windowEnd) {
    }

    @Schema(name = "ChatWaitlistJoinResponse")
    record JoinResponse(UUID waitlistEntryId, int position) {
    }

    @Schema(name = "ChatWaitlistOfferRequest")
    record OfferRequest(@NotNull Instant slotStart, @Size(max = 64) String patientRef) {
    }

    @Schema(name = "ChatWaitlistAcceptResponse")
    record AcceptResponse(UUID appointmentId, String status) {
    }

    private final WaitlistService service;
    private final TenantScope tenantScope;
    private final PatientRefs refs;

    InternalWaitlistController(WaitlistService service, TenantScope tenantScope, PatientRefs refs) {
        this.service = service;
        this.tenantScope = tenantScope;
        this.refs = refs;
    }

    @Idempotent
    @PostMapping("/internal/v1/tenants/{tid}/waitlist")
    @ResponseStatus(HttpStatus.CREATED)
    JoinResponse join(@PathVariable UUID tid, @Valid @RequestBody JoinRequest req) {
        requireIdentity(tid);
        return tenantScope.run(tid, () -> {
            UUID patientId = patient(req.patientRef());
            var r = service.joinFromChat(tid, patientId, req.doctorId(), req.specialtyCode(), req.date(), req.windowStart(), req.windowEnd());
            return new JoinResponse(r.waitlistEntryId(), r.position());
        });
    }

    @Idempotent
    @PostMapping("/internal/v1/tenants/{tid}/waitlist/offers/{entryId}/accept")
    AcceptResponse accept(@PathVariable UUID tid, @PathVariable UUID entryId, @Valid @RequestBody OfferRequest req) {
        ServiceIdentity edge = requireIdentity(tid);
        return tenantScope.run(tid, () -> {
            var r = service.acceptFromChat(tid, entryId, req.patientRef() == null ? null : patient(req.patientRef()), req.slotStart(), edge.serviceId());
            return new AcceptResponse(r.appointmentId(), r.status());
        });
    }

    @Idempotent
    @PostMapping("/internal/v1/tenants/{tid}/waitlist/offers/{entryId}/decline")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void decline(@PathVariable UUID tid, @PathVariable UUID entryId, @Valid @RequestBody OfferRequest req) {
        requireIdentity(tid);
        tenantScope.run(tid, () -> {
            service.declineFromChat(tid, entryId, req.patientRef() == null ? null : patient(req.patientRef()), req.slotStart());
            return null;
        });
    }

    private static ServiceIdentity requireIdentity(UUID tid) {
        ServiceIdentity edge = InternalCaller.current();
        if (!edge.mayAct(tid)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        }
        return edge;
    }

    private UUID patient(String patientRef) {
        return refs.patientIdFor(patientRef).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "patient-not-found", "Patient not found",
                "patientRef does not reference a patient in this clinic."));
    }
}

package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.iam.api.InternalCaller;
import com.nabd.hms.iam.api.ServiceIdentity;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** CLN-058: what the Patient Access Edge offers and books for a prepaid video consultation (service identity, tenant in the path). */
@RestController
class InternalTeleconsultController {

    @Schema(name = "InternalTeleconsultBookRequest")
    record BookRequest(@NotBlank String patientRef, @NotNull UUID doctorId, @NotNull Instant startTime, @Size(max = 64) String actedByRef) {
    }

    private final TeleconsultService service;

    InternalTeleconsultController(TeleconsultService service) {
        this.service = service;
    }

    /** Empty items when video is off for the clinic (plan, owner switch) or no doctor offers it: the bot then shows no video option. */
    @GetMapping("/internal/v1/tenants/{tid}/teleconsult/doctors")
    Map<String, Object> doctors(@PathVariable UUID tid) {
        caller(tid);
        return Map.of("items", service.offered(tid));
    }

    /** 201 with the 15-minute hold and the payment link. 409 SLOT_TAKEN, 409 TELECONSULT_NOT_OFFERED, 409 GATEWAY_NOT_CONNECTED. */
    @Idempotent
    @PostMapping("/internal/v1/tenants/{tid}/teleconsult/appointments")
    ResponseEntity<Map<String, Object>> book(@PathVariable UUID tid, @Valid @RequestBody BookRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.book(tid, caller(tid), req.patientRef(), req.doctorId(), req.startTime(), req.actedByRef()));
    }

    private static ServiceIdentity caller(UUID tid) {
        ServiceIdentity edge = InternalCaller.current();
        if (!edge.mayAct(tid)) throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        return edge;
    }
}

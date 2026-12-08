package com.nabd.hms.engagement;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.InternalCaller;
import com.nabd.hms.iam.api.ServiceIdentity;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * COM-058: the chat edge opens a complaint for the person behind {@code patientRef} (service identity, allowed to act for the clinic; the patient is the Edge's
 * opaque reference, never an id). The patient's words travel in {@code description} over the internal channel and are sealed here (the Edge holds no data key,
 * as for feedback); they are never logged. The tenant is in the path (not the spec's body field) so the service identity's clinic allow-list and the idempotency key both apply, as for the privacy intake (PLT-047). The answer is the public reference the Edge shows the patient.
 */
@RestController
class InternalComplaintController {

    @Schema(name = "Com058InternalComplaintCreate")
    record Body(@NotBlank @Size(max = 80) String patientRef, @NotBlank @Size(max = 40) String category,
                @Size(max = ComplaintService.MAX_TEXT) String description, UUID encounterId) {
    }

    @Schema(name = "Com058InternalComplaintCreated")
    record Response(String complaintRef) {
    }

    private final ComplaintService service;
    private final TenantScope scope;

    InternalComplaintController(ComplaintService service, TenantScope scope) {
        this.service = service;
        this.scope = scope;
    }

    @Idempotent
    @PostMapping("/internal/v1/tenants/{tid}/complaints")
    @ResponseStatus(HttpStatus.CREATED)
    Response create(@PathVariable UUID tid, @Valid @RequestBody Body b) {
        ServiceIdentity edge = InternalCaller.current();
        if (!edge.mayAct(tid)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        }
        return new Response(scope.run(tid, () -> service.createFromChat(edge.serviceId(), b.patientRef(), b.category(), b.description(), b.encounterId())).complaintRef());
    }
}

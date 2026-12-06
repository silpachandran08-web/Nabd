package com.nabd.hms.clinical;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.InternalCaller;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * COM-047: the chat edge hands over what a patient entered in the pre-visit Flow. The Edge never learns an appointment or patient id:
 * the single-use token the message carried names them, and an unknown, expired or used token is always the same 409 INTAKE_LINK_INVALID.
 */
@RestController
class InternalIntakeController {

    @Schema(name = "IntakeOfferCheckRequest")
    record CheckRequest(@NotNull UUID tenantId, @NotBlank @Size(max = 200) String token) {
    }

    @Schema(name = "IntakeOfferCheckResponse")
    record CheckResponse(boolean valid) {
    }

    @Schema(name = "IntakeSubmitRequest")
    record SubmitRequest(@NotNull UUID tenantId, @NotBlank @Size(max = 200) String token, @NotNull @Valid IntakeAnswers answers,
                         @Size(max = 3) List<UUID> mediaRefs) {
    }

    @Schema(name = "IntakeSubmitResponse")
    record SubmitResponse(UUID submissionId) {
    }

    private final IntakeService service;
    private final TenantScope tenantScope;

    InternalIntakeController(IntakeService service, TenantScope tenantScope) {
        this.service = service;
        this.tenantScope = tenantScope;
    }

    @PostMapping("/internal/v1/intake-offers/check")
    CheckResponse check(@Valid @RequestBody CheckRequest req) {
        mayAct(req.tenantId());
        return new CheckResponse(tenantScope.run(req.tenantId(), () -> service.valid(req.token())));
    }

    @PostMapping("/internal/v1/intake-submissions")
    @ResponseStatus(HttpStatus.CREATED)
    SubmitResponse submit(@Valid @RequestBody SubmitRequest req) {
        mayAct(req.tenantId());
        return new SubmitResponse(tenantScope.run(req.tenantId(), () -> service.submit(req.token(), req.answers(), req.mediaRefs())));
    }

    private static void mayAct(UUID tenantId) {
        if (!InternalCaller.current().mayAct(tenantId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        }
    }
}

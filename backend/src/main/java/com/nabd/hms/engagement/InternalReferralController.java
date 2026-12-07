package com.nabd.hms.engagement;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.iam.api.InternalCaller;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * COM-059: the patient-edge relays. The service identity (PLT-009) must be allowed to act for the clinic; the patient is named by the Edge's opaque patientRef,
 * never by an id. The tenant is a query parameter on the GET (the spec path has none) and a body field on the POST.
 */
@RestController
class InternalReferralController {

    @Schema(name = "ReferralCodeResponse")
    record CodeResponse(String code, String link) {
    }

    @Schema(name = "ReferralAttributionRequest")
    record AttributionRequest(@NotNull UUID tenantId, @NotBlank @Size(max = 12) String code, @NotBlank @Size(max = 80) String newPatientRef) {
    }

    @Schema(name = "ReferralAttributionResponse")
    record AttributionResponse(UUID attributionId) {
    }

    private final ReferralProgramService service;

    InternalReferralController(ReferralProgramService service) {
        this.service = service;
    }

    @GetMapping("/internal/v1/patients/{patientRef}/referral-code")
    CodeResponse code(@PathVariable String patientRef, @RequestParam UUID tenantId) {
        mayAct(tenantId);
        ReferralProgramService.CodeLink l = service.codeFor(tenantId, patientRef);
        return new CodeResponse(l.code(), l.link());
    }

    @Idempotent
    @PostMapping("/internal/v1/referrals/attributions")
    @ResponseStatus(HttpStatus.CREATED)
    AttributionResponse attribute(@Valid @RequestBody AttributionRequest r) {
        mayAct(r.tenantId());
        return new AttributionResponse(service.attribute(r.tenantId(), r.code(), r.newPatientRef()));
    }

    private static void mayAct(UUID tenantId) {
        if (!InternalCaller.current().mayAct(tenantId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "This service identity may not act for that clinic.");
        }
    }
}

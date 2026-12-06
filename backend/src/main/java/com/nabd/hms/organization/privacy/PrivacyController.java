package com.nabd.hms.organization.privacy;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.common.StepUpVerifier;
import com.nabd.hms.organization.setup.dto.ConsentContactWriteRequest;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** IDC-025: privacy health metrics (read by the ADM-033 card) and the facility's named grievance officer. */
@RestController
class PrivacyController {

    @Schema(name = "PrivacyMetrics")
    record MetricsResponse(double consentCoveragePct, int openDsr, int overdueDsr, int pendingBtgReviews, int noticeReackBacklog, boolean grievanceContactMissing) {
    }

    @Schema(name = "GrievanceContactRequest")
    record GrievanceRequest(@NotBlank @Size(max = 200) String name, @NotBlank @Email @Size(max = 200) String email, @Size(max = 40) String phone,
                            @Schema(description = "The facility; omitted or equal to the signed-in clinic") UUID facilityId) {
    }

    private final PrivacyService service;
    private final StepUpVerifier stepUp;

    PrivacyController(PrivacyService service, StepUpVerifier stepUp) {
        this.service = service;
        this.stepUp = stepUp;
    }

    @GetMapping("/v1/settings/privacy/metrics")
    @PreAuthorize("hasAuthority('setup:view')")
    MetricsResponse metrics(@RequestParam(required = false) UUID facilityId) {
        PrivacyService.Metrics m = service.metrics(facilityId);
        return new MetricsResponse(m.consentCoveragePct(), m.openDsr(), m.overdueDsr(), m.pendingBtgReviews(), m.noticeReackBacklog(), m.grievanceContactMissing());
    }

    @PutMapping("/v1/settings/privacy/grievance-contact")
    @PreAuthorize("hasAuthority('setup:edit')")
    void setGrievanceContact(@CurrentStaff UUID staffId, @Valid @RequestBody GrievanceRequest req, HttpServletRequest http,
                             @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        stepUp.require(stepUpToken, staffId);
        service.setGrievanceContact(staffId, RequestMeta.clientIp(http), req.facilityId(), new ConsentContactWriteRequest(req.name(), req.email(), req.phone()));
    }
}

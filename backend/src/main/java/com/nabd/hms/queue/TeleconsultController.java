package com.nabd.hms.queue;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.organization.api.RequiresEntitlement;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * CLN-058: the clinic's video-consultation switch and each doctor's fee. shortcut: the spec's staff:edit is not a permission in this
 * codebase; setup:edit (the working-hours and directory-profile writer) is used, and the clinic switch is additionally Owner-only.
 * The plan module is "teleconsult" (403 MODULE_NOT_IN_PLAN when the plan lacks it; the spec's NOT_ENTITLED).
 */
@RestController
class TeleconsultController {

    @Schema(name = "TeleconsultSwitchRequest")
    record SwitchRequest(boolean enabled, boolean acknowledged) {
    }

    @Schema(name = "TeleconsultDoctorRequest")
    record DoctorRequest(boolean enabled, @Size(max = 40) String feeChargeCode, @Min(5) @Max(120) Integer slotMinutes) {
    }

    private final TeleconsultService service;

    TeleconsultController(TeleconsultService service) {
        this.service = service;
    }

    @GetMapping("/v1/teleconsult/settings")
    @PreAuthorize("hasAuthority('setup:view')")
    TeleconsultService.TenantView settings() {
        return service.view();
    }

    @PutMapping("/v1/teleconsult/settings")
    @PreAuthorize("hasAuthority('setup:edit')")
    @RequiresEntitlement("teleconsult")
    TeleconsultService.TenantView setSwitch(@CurrentStaff UUID staffId, @Valid @RequestBody SwitchRequest req, HttpServletRequest http) {
        return service.setEnabled(req.enabled(), req.acknowledged(), staffId, RequestMeta.clientIp(http));
    }

    @PutMapping("/v1/doctors/{id}/teleconsult")
    @PreAuthorize("hasAuthority('setup:edit')")
    @RequiresEntitlement("teleconsult")
    TeleconsultService.DoctorView putDoctor(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody DoctorRequest req, HttpServletRequest http) {
        return service.putDoctor(id, req.enabled(), req.feeChargeCode(), req.slotMinutes(), staffId, RequestMeta.clientIp(http));
    }
}

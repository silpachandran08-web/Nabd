package com.nabd.hms.organization.hospitalmodule;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.StepUpVerifier;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * HOS-002. The story names org:settings:read / org:settings:write; the permission model has a fixed module:action set, so reading is
 * any signed-in staff (navigation of every hospital role needs the modes, as /v1/me/entitlements does) and every change is setup:edit
 * (owner) plus step-up.
 */
@RestController
class HospitalModuleController {

    @Schema(name = "HospitalModuleItem")
    record ItemDto(String module, boolean entitled, String mode, UUID partnerConnectionId, int version) {
    }

    @Schema(name = "HospitalModuleList")
    record ListResponse(List<ItemDto> items) {
    }

    @Schema(name = "HospitalModuleChangeRequest")
    record ChangeRequest(@NotNull String mode, UUID partnerConnectionId, @NotBlank @Size(max = 200) String reason) {
    }

    @Schema(name = "HospitalModuleChangeResponse")
    record ChangeResponse(String module, String mode, int version) {
    }

    private final HospitalModuleService service;
    private final StepUpVerifier stepUp;

    HospitalModuleController(HospitalModuleService service, StepUpVerifier stepUp) {
        this.service = service;
        this.stepUp = stepUp;
    }

    @GetMapping("/v1/hospital/modules")
    @PreAuthorize("isAuthenticated()")
    ListResponse list() {
        return new ListResponse(service.list().stream()
                .map(i -> new ItemDto(i.module(), i.entitled(), i.mode(), i.partnerConnectionId(), i.version())).toList());
    }

    @PutMapping("/v1/hospital/modules/{module}")
    @PreAuthorize("hasAuthority('setup:edit')")
    ChangeResponse change(@CurrentStaff UUID staffId, @PathVariable String module, @Valid @RequestBody ChangeRequest req,
                          @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        stepUp.require(stepUpToken, staffId);
        HospitalModuleService.Item i = service.change(staffId, module, req.mode(), req.partnerConnectionId(), req.reason());
        return new ChangeResponse(i.module(), i.mode(), i.version());
    }
}

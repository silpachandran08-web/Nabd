package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** CLN-052: the child's vaccine calendar. Every call passes the IDC-001 read gate; the skip is a write (specialty_ped:edit, plan-gated by SpecialtyWriteGuard). */
@RestController
@RequestMapping("/v1/specialty/ped/patients/{patientId}/vaccine-schedule")
public class VaccineScheduleController {

    @Schema(name = "VaccineDoseSkipRequest")
    public record SkipRequest(@NotBlank @Size(max = 500) @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String reason) {
    }

    private final VaccineScheduleService service;
    private final ClinicalReadScope scopes;

    VaccineScheduleController(VaccineScheduleService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @GetMapping
    @PreAuthorize("hasAnyAuthority('specialty_ped:view','nursing:view')")
    public VaccineScheduleService.Schedule get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId) {
        scopes.requirePatient(scopes.resolve(jwt), patientId);
        return service.schedule(patientId);
    }

    @PutMapping("/{doseCode}/skip")
    @PreAuthorize("hasAuthority('specialty_ped:edit')")
    public VaccineScheduleService.Dose skip(@AuthenticationPrincipal Jwt jwt, @CurrentStaff UUID staffId, @PathVariable UUID patientId,
                                            @PathVariable @Pattern(regexp = "^[A-Za-z0-9_.-]{1,40}$") String doseCode, @Valid @RequestBody SkipRequest req,
                                            HttpServletRequest http) {
        scopes.requirePatient(scopes.resolve(jwt), patientId);
        return service.skip(staffId, RequestMeta.clientIp(http), patientId, doseCode, req.reason());
    }
}

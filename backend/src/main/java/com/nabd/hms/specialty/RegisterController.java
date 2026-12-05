package com.nabd.hms.specialty;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** CLN-046: chronic disease registers. Reading needs the GP specialty view authority; enrolling needs its edit; setting a register's targets and review interval is a clinical approval. */
@RestController
@RequestMapping("/v1/specialty/registers")
public class RegisterController {

    @Schema(name = "SpecialtyRegisterEnrolRequest")
    public record EnrolRequest(@NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId) {
    }

    @Schema(name = "SpecialtyRegisterEnrolled")
    public record Enrolled(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID enrolmentId) {
    }

    @Schema(name = "SpecialtyRegisterConfigRequest")
    public record ConfigRequest(@Min(1) @Max(730) @Schema(nullable = true, description = "Days between reviews; omit to keep") Integer reviewDays,
                                @Schema(nullable = true, description = "Out-of-range targets: bp{systolicMin,systolicMax,diastolicMin,diastolicMax}, hba1c{min,max}, glucose{fasting|random|post_prandial:{min,max}} (glucose in mg/dL); omit to keep, {} to clear") Map<String, Object> targets,
                                @Schema(nullable = true, description = "Enrol on a matching saved diagnosis; omit to keep") Boolean autoEnrol) {
    }

    private final RegisterService service;

    RegisterController(RegisterService service) {
        this.service = service;
    }

    @PhiRead("registers_list")
    @GetMapping
    @PreAuthorize("hasAuthority('specialty_gp:view')")
    public RegisterService.RegisterList list(@AuthenticationPrincipal Jwt jwt) {
        return service.list(jwt);
    }

    @PutMapping("/{registerId}/config")
    @PreAuthorize("hasAuthority('clinical:approve')")
    public RegisterService.RegisterItem config(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID registerId, @Valid @RequestBody ConfigRequest req,
                                               HttpServletRequest http) {
        return service.saveConfig(jwt, registerId, req.reviewDays(), req.targets(), req.autoEnrol(), RequestMeta.clientIp(http));
    }

    @PhiRead("register_patients_list")
    @GetMapping("/{registerId}/patients")
    @PreAuthorize("hasAuthority('specialty_gp:view')")
    public RegisterService.PatientPage patients(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID registerId,
                                                @RequestParam(defaultValue = "all") String status,
                                                @RequestParam(required = false) String cursor,
                                                @RequestParam(defaultValue = "50") int limit) {
        return service.patients(jwt, registerId, status, cursor, limit);
    }

    @Idempotent
    @PostMapping("/{registerId}/enrolments")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('specialty_gp:edit')")
    public Enrolled enrol(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID registerId, @Valid @RequestBody EnrolRequest req, HttpServletRequest http) {
        return new Enrolled(service.enrol(jwt, registerId, req.patientId(), "manual", RequestMeta.clientIp(http)));
    }
}

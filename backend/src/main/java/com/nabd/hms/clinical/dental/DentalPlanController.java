package com.nabd.hms.clinical.dental;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.LabWorkList;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.PlanCreated;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.PlanList;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.PlanRequest;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.StageUpdate;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.StageView;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** CLN-051: staged dental plans with lab work. Writes follow the specialty entitlement gate (SpecialtyWriteGuard) like the rest of /v1/specialty/dental. */
@Validated
@RestController
@RequestMapping("/v1/specialty/dental")
public class DentalPlanController {

    private final DentalPlanService service;
    private final ClinicalReadScope scopes;

    DentalPlanController(DentalPlanService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    /** Idempotent: an estimate that already has a plan returns that plan's id again. */
    @Transactional
    @Idempotent
    @PostMapping("/plans")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('specialty_dental:edit')")
    public PlanCreated create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PlanRequest req, HttpServletRequest http) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, req.patientId());
        return new PlanCreated(service.create(scope.tenantId(), scope.staffId(), RequestMeta.clientIp(http), req));
    }

    @Transactional
    @Idempotent
    @PatchMapping("/plans/{planId}/stages/{stageId}")
    @PreAuthorize("hasAuthority('specialty_dental:edit')")
    public StageView updateStage(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID planId, @PathVariable UUID stageId,
                                 @Valid @RequestBody StageUpdate req, HttpServletRequest http) {
        ReadScope scope = scopes.resolve(jwt);
        UUID patientId = service.patientOf(scope.tenantId(), planId);
        scopes.requirePatient(scope, patientId);
        return service.updateStage(scope.tenantId(), scope.staffId(), RequestMeta.clientIp(http), planId, stageId, req);
    }

    /** One patient's plans, or (no patientId) the clinic's plans the caller may read, e.g. status=active for the pending-plans widget. */
    @Transactional
    @PhiRead("dental_plan_list")
    @GetMapping("/plans")
    @PreAuthorize("hasAuthority('specialty_dental:view')")
    public PlanList plans(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) UUID patientId,
                          @RequestParam(required = false) @Pattern(regexp = "active|completed|cancelled") String status) {
        ReadScope scope = scopes.resolve(jwt);
        if (patientId != null) scopes.requirePatient(scope, patientId);
        return service.plans(scope, patientId, status);
    }

    @Transactional
    @PhiRead("dental_lab_work_list")
    @GetMapping("/lab-work")
    @PreAuthorize("hasAuthority('specialty_dental:view')")
    public LabWorkList labWork(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) @Pattern(regexp = "due|overdue") String status) {
        return service.labWork(scopes.resolve(jwt), status);
    }
}

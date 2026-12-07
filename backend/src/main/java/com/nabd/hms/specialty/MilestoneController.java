package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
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

import java.util.List;
import java.util.UUID;

/** CLN-053: the milestone checklist of a visit. Reads pass the IDC-001 gate; the write is specialty_ped:edit (plan-gated by SpecialtyWriteGuard). */
@RestController
@RequestMapping("/v1/specialty/ped/visits/{queueEntryId}/milestones")
public class MilestoneController {

    @Schema(name = "MilestoneItemInput")
    public record ItemRequest(@NotBlank @Pattern(regexp = "^[A-Za-z0-9_.-]{1,40}$") @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String code,
                              @NotBlank @Pattern(regexp = "achieved|not_yet|concern") @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status) {
    }

    @Schema(name = "MilestonesRequest")
    public record Request(@NotBlank @Pattern(regexp = "^[A-Za-z0-9_.-]{1,20}$") @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String ageBand,
                          @NotNull @Size(min = 1, max = 100) @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<@Valid @NotNull ItemRequest> items) {
    }

    private final MilestoneService service;
    private final ClinicalReadScope scopes;

    MilestoneController(MilestoneService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @GetMapping
    @PreAuthorize("hasAnyAuthority('specialty_ped:view','nursing:view')")
    public MilestoneService.Checklist get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        scopes.requirePatient(scopes.resolve(jwt), service.patientOf(queueEntryId));
        return service.checklist(queueEntryId);
    }

    @PutMapping
    @PreAuthorize("hasAuthority('specialty_ped:edit')")
    public MilestoneService.Checklist put(@AuthenticationPrincipal Jwt jwt, @CurrentStaff UUID staffId, @PathVariable UUID queueEntryId,
                                          @Valid @RequestBody Request req, HttpServletRequest http) {
        scopes.requirePatient(scopes.resolve(jwt), service.patientOf(queueEntryId));
        return service.record(staffId, RequestMeta.clientIp(http), queueEntryId, req.ageBand(),
                req.items().stream().map(i -> new MilestoneService.ItemInput(i.code(), i.status())).toList());
    }
}

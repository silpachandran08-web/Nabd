package com.nabd.hms.clinical;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.clinical.dto.ConditionResponse;
import com.nabd.hms.clinical.dto.ConditionWriteRequest;
import com.nabd.hms.clinical.dto.DueConditionResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/v1/clinical")
public class ConditionController {

    private final ConditionService service;
    private final ClinicalReadScope scopes;

    ConditionController(ConditionService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @org.springframework.transaction.annotation.Transactional // IDC-001: caller lookup, gate and read share one pool connection
    @com.nabd.hms.shared.phiread.PhiRead("conditions")
    @GetMapping("/patients/{patientId}/conditions")
    @PreAuthorize("hasAuthority('clinical:view')")
    public List<ConditionResponse> list(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        return service.list(scope.tenantId(), patientId);
    }

    @PostMapping("/patients/{patientId}/conditions")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('clinical:edit')")
    public ConditionResponse add(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID patientId,
                                  @Valid @RequestBody ConditionWriteRequest req) {
        return service.add(tenantId, patientId, staffId, req);
    }

    @PatchMapping("/conditions/{id}/resolve")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public void resolve(@CurrentTenant UUID tenantId, @PathVariable UUID id) {
        service.resolve(tenantId, id);
    }

    /** NB-077's clinic-wide "chronic review due" list — derived from review_due_date, not a manual flag. */
    @org.springframework.transaction.annotation.Transactional // IDC-001: caller lookup, gate and read share one pool connection
    @com.nabd.hms.shared.phiread.PhiRead("conditions_due_list")
    @GetMapping("/conditions/due")
    @PreAuthorize("hasAuthority('clinical:view')")
    public List<DueConditionResponse> due(@AuthenticationPrincipal Jwt jwt) {
        ReadScope scope = scopes.resolve(jwt);
        return scopes.permitted(scope, service.due(scope), DueConditionResponse::patientId); // IDC-027: policy decides every row
    }
}

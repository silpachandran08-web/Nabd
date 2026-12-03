package com.nabd.hms.exchange.policy;

import com.nabd.hms.common.StepUpVerifier;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * IDC-029: Settings, Privacy and Access. Reading and every change is setup:edit (owner; the story's privacy:* permission does not
 * exist in the fixed module:action set). A change needs the owner's TOTP step-up bound to "access-policy" and is audited.
 */
@RestController
class AccessPolicyController {

    @Schema(name = "AccessPolicyView")
    record PolicyView(AccessPolicyService.Policy policy) {
    }

    @Schema(name = "DepartmentVisibilityView")
    record CellsView(List<AccessPolicyService.Cell> cells, long policyVersion) {
    }

    @Schema(name = "DepartmentVisibilityRequest")
    record CellsRequest(@NotNull List<AccessPolicyService.Cell> cells) {
    }

    @Schema(name = "SensitiveCategoriesView")
    record RulesView(List<AccessPolicyService.Rule> rules, long policyVersion) {
    }

    @Schema(name = "SensitiveCategoriesRequest")
    record RulesRequest(@NotNull List<AccessPolicyService.Rule> rules) {
    }

    @Schema(name = "AccessPolicyFull")
    record Full(AccessPolicyService.Policy policy, List<AccessPolicyService.Cell> cells, List<AccessPolicyService.Rule> rules) {
    }

    private final AccessPolicyService service;
    private final StepUpVerifier stepUp;

    AccessPolicyController(AccessPolicyService service, StepUpVerifier stepUp) {
        this.service = service;
        this.stepUp = stepUp;
    }

    @GetMapping("/v1/settings/privacy/access-policy")
    @PreAuthorize("hasAuthority('setup:edit')")
    ResponseEntity<Full> get() {
        AccessPolicyService.Snapshot s = service.snapshot();
        return ResponseEntity.ok().eTag("\"" + s.policy().policyVersion() + "\"").body(new Full(s.policy(), s.cells(), s.rules()));
    }

    @PutMapping("/v1/settings/privacy/access-policy")
    @PreAuthorize("hasAuthority('setup:edit')")
    ResponseEntity<Full> putPolicy(@AuthenticationPrincipal Jwt jwt, @RequestBody @Valid AccessPolicyService.PolicyChange body,
                                   @io.swagger.v3.oas.annotations.Parameter(required = true) @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                   @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        UUID staff = UUID.fromString(jwt.getSubject());
        service.changePolicy(staff, ifMatch, stepUp.requireFor(stepUpToken, staff, AccessPolicyService.STEP_UP_TARGET).assertionId(), body);
        return get();
    }

    @PutMapping("/v1/settings/privacy/department-visibility")
    @PreAuthorize("hasAuthority('setup:edit')")
    ResponseEntity<Full> putCells(@AuthenticationPrincipal Jwt jwt, @RequestBody @Valid CellsRequest body,
                                  @io.swagger.v3.oas.annotations.Parameter(required = true) @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                  @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        UUID staff = UUID.fromString(jwt.getSubject());
        service.changeCells(staff, ifMatch, stepUp.requireFor(stepUpToken, staff, AccessPolicyService.STEP_UP_TARGET).assertionId(), body.cells());
        return get();
    }

    @PutMapping("/v1/settings/privacy/sensitive-categories")
    @PreAuthorize("hasAuthority('setup:edit')")
    ResponseEntity<Full> putRules(@AuthenticationPrincipal Jwt jwt, @RequestBody @Valid RulesRequest body,
                                  @io.swagger.v3.oas.annotations.Parameter(required = true) @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                  @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken) {
        UUID staff = UUID.fromString(jwt.getSubject());
        service.changeRules(staff, ifMatch, stepUp.requireFor(stepUpToken, staff, AccessPolicyService.STEP_UP_TARGET).assertionId(), body.rules());
        return get();
    }
}

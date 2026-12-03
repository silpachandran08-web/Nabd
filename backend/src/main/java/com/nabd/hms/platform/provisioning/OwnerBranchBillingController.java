package com.nabd.hms.platform.provisioning;

import com.nabd.hms.common.RequestMeta;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PLT-025: PUT /v1/organization/branches/{tenantId}/billing-settings. setup:edit; the service requires the brand's owner account. */
@RestController
@RequestMapping("/v1/organization/branches/{tenantId}/billing-settings")
class OwnerBranchBillingController {

    /** taxMode group = bill through the group GSTIN, own = this branch's GSTIN; stateCode is the 2-digit GST state code of the branch. */
    record BillingSettingsRequest(@NotBlank @Pattern(regexp = "group|own") String taxMode,
                                  @NotBlank @Pattern(regexp = "[0-9]{2}") String stateCode,
                                  @Pattern(regexp = "[0-9A-Za-z]{15}") String gstin) {
    }

    private final OwnerBranchBillingService service;

    OwnerBranchBillingController(OwnerBranchBillingService service) {
        this.service = service;
    }

    @PutMapping
    @PreAuthorize("hasAuthority('setup:edit')")
    OwnerBranchBillingService.Settings put(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID tenantId, @Valid @RequestBody BillingSettingsRequest req,
                                          HttpServletRequest http) {
        return service.update(UUID.fromString(jwt.getClaimAsString("tenantId")), UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), tenantId, req.taxMode(), req.stateCode(), req.gstin());
    }
}

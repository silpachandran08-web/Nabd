package com.nabd.hms.clinical;

import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.common.RequestMeta;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** CLN-033: the effective alert tiers for the Rx pad, and the CSO's version switch (platform token, kb_import:edit, as the
 * CLN-019 / CLN-032 loaders next to it). */
@RestController
class AlertTierController {

    @io.swagger.v3.oas.annotations.media.Schema(name = "AlertTierVersionRequest")
    public record ActivateRequest(@Size(max = 200) String csoAckRef, @Size(max = 500) String reason,
                                  @NotEmpty @Size(max = 50) List<@Valid Row> tiers) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "AlertTierRow")
    public record Row(@NotBlank @Size(max = 20) String kind, @NotBlank @Size(max = 20) String severity, @NotBlank @Size(max = 20) String tier) {
    }

    private final AlertTierService service;
    private final PrescriptionService prescriptions;

    AlertTierController(AlertTierService service, PrescriptionService prescriptions) {
        this.service = service;
        this.prescriptions = prescriptions;
    }

    /** Reference data for the clinic's region: no patient data. */
    @GetMapping("/v1/clinical/alert-tiers")
    @ClinicalReadScope.NoPatientData
    @PreAuthorize("hasAuthority('clinical:view')")
    public Map<String, Object> tiers(@CurrentTenant UUID tenantId) {
        return prescriptions.alertTiers(tenantId);
    }

    @PostMapping("/internal/v1/clinical/alert-tiers/{region}/versions")
    @PreAuthorize("hasAuthority('kb_import:edit')")
    public Map<String, Object> activate(@PathVariable String region, @Valid @RequestBody ActivateRequest req,
                                        @AuthenticationPrincipal Jwt jwt, HttpServletRequest http) {
        return service.activate(region, req.tiers().stream().map(r -> new AlertTierService.TierRow(r.kind(), r.severity(), r.tier())).toList(),
                req.csoAckRef(), req.reason(), UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
    }
}

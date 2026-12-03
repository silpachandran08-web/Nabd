package com.nabd.hms.clinical.settings;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.shared.Idempotent;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * CLN-011: effective clinical settings. The spec names 'clinic_setup:edit' for the clinic level; the RBAC matrix has no such
 * permission, so the clinic setup permission that exists (setup:edit, the owner's) guards it.
 */
@RestController
@RequestMapping("/v1/clinical/settings")
public class ClinicalSettingsController {

    private final ClinicalSettingsService service;

    ClinicalSettingsController(ClinicalSettingsService service) {
        this.service = service;
    }

    /** level=clinic returns the clinic view (clinic over Nabd) for the owner's defaults card; otherwise the caller's own. */
    @GetMapping
    @com.nabd.hms.clinical.ClinicalReadScope.NoPatientData
    @PreAuthorize("hasAnyAuthority('clinical:view', 'setup:edit')")
    public Map<String, Object> get(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId,
                                   @RequestParam(required = false) String level) {
        return service.effective(tenantId, "clinic".equals(level) ? null : staffId);
    }

    @PatchMapping("/clinic")
    @Idempotent
    @PreAuthorize("hasAuthority('setup:edit')")
    public Map<String, Object> patchClinic(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        return service.change(tenantId, staffId, null, body);
    }

    @PatchMapping("/me")
    @Idempotent
    @PreAuthorize("hasAuthority('clinical:edit')")
    public Map<String, Object> patchMe(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        return service.change(tenantId, staffId, staffId, body);
    }
}

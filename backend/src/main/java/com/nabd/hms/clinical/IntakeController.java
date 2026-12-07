package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.AllergyResponse;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * COM-047: the consult reads what the patient said before the visit (always labelled patient-reported) and a clinician can confirm one
 * allergy into the register. The clinic switch is a setup setting.
 */
@RestController
class IntakeController {

    @Schema(name = "VisitIntakeSettings")
    record Settings(boolean enabled) {
    }

    @Schema(name = "VisitIntakeSettingsRequest")
    record SettingsRequest(@NotNull Boolean enabled) {
    }

    @Schema(name = "VisitIntakeAllergyConfirmRequest")
    record ConfirmRequest(@NotBlank @Pattern(regexp = "mild|moderate|severe") String severity,
                          @Pattern(regexp = "drug|food|environmental|other") String category,
                          @Size(max = 500) String reaction) {
    }

    private final IntakeService service;
    private final ClinicalReadScope scopes;

    IntakeController(IntakeService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @org.springframework.transaction.annotation.Transactional
    @com.nabd.hms.shared.phiread.PhiRead("visit_intake")
    @GetMapping("/v1/clinical/patients/{patientId}/intake")
    @PreAuthorize("hasAuthority('clinical:view')")
    public List<IntakeService.View> list(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        return service.forPatient(patientId);
    }

    @PostMapping("/v1/clinical/intake/{submissionId}/allergies/{index}/confirm")
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('clinical:edit')")
    public AllergyResponse confirm(@CurrentStaff UUID staffId, @PathVariable UUID submissionId, @PathVariable int index,
                                   @Valid @RequestBody ConfirmRequest req, HttpServletRequest http) {
        return service.confirmAllergy(submissionId, index, req.category(), req.severity(), req.reaction(), staffId, RequestMeta.clientIp(http));
    }

    @ClinicalReadScope.NoPatientData // the clinic's own switch, no patient data
    @GetMapping("/v1/setup/intake-settings")
    @PreAuthorize("hasAuthority('setup:view')")
    public Settings settings() {
        return new Settings(service.enabled());
    }

    @PutMapping("/v1/setup/intake-settings")
    @PreAuthorize("hasAuthority('setup:edit')")
    public Settings put(@CurrentStaff UUID staffId, @Valid @RequestBody SettingsRequest req, HttpServletRequest http) {
        return new Settings(service.setEnabled(req.enabled(), staffId, RequestMeta.clientIp(http)));
    }
}

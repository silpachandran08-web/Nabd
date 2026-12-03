package com.nabd.hms.clinical;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.exchange.api.ClinicalReadPolicy;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * IDC-029: "who can see this". Runs the same facts and the same policy decision point as a real read (ClinicalReadScope.simulate), for
 * one staff member and one patient, and says Permit or Deny with the deciding policy ids. It reads nothing about the patient beyond
 * the facts and returns no clinical data. setup:edit only (it reveals who can read whom). It is a POST that changes nothing.
 */
@RestController
class PrivacySimulatorController {

    @Schema(name = "AccessSimulationRequest")
    record Request(@NotNull UUID staffId, @NotNull UUID patientId, String resourceType) {
    }

    @Schema(name = "AccessSimulation")
    record Result(String decision, List<String> determiningPolicies, String explanation) {
    }

    private static final Map<String, String> EXPLAIN = Map.ofEntries(
            Map.entry("permit-clinical-read", "No rule hides this patient from this person."),
            Map.entry("visibility-same-dept", "The patient was seen only in other departments and the person is not on the care team."),
            Map.entry("visibility-care-team-only", "The facility shows records to the care team only and the person is not on it."),
            Map.entry("visibility-dept-deny", "A department rule hides this department's patients from the person's department."),
            Map.entry("scope-own-patients", "The person sees only patients they treat."),
            Map.entry("floor-staff-unverified", "The person has not completed email and mobile verification."),
            Map.entry("floor-patient-missing", "No such patient in this clinic."),
            Map.entry("floor-consent-default-deny", "The patient has not given data-processing consent."),
            Map.entry("floor-consent-withdrawn", "The patient withdrew data-processing consent."),
            Map.entry("floor-role-no-clinical-notes", "This role never reads clinical notes."));

    private final ClinicalReadScope scope;

    PrivacySimulatorController(ClinicalReadScope scope) {
        this.scope = scope;
    }

    @PostMapping("/v1/settings/privacy/simulate")
    @PreAuthorize("hasAuthority('setup:edit')")
    Result simulate(@AuthenticationPrincipal Jwt jwt, @RequestBody @Valid Request req) {
        ClinicalReadPolicy.Action action = "clinical_note".equals(req.resourceType()) ? ClinicalReadPolicy.Action.READ_NOTE : ClinicalReadPolicy.Action.READ_PATIENT;
        ClinicalReadScope.Simulated s = scope.simulate(UUID.fromString(jwt.getClaimAsString("tenantId")), req.staffId(), req.patientId(), action);
        if (s == null) {
            throw ApiException.notFound();
        }
        ClinicalReadPolicy.Decision d = s.decision();
        if (d.error()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "policy-unavailable", "Policy engine unavailable", "The access decision could not be made. Try again.");
        }
        String why = d.policyIds().stream().map(id -> EXPLAIN.getOrDefault(id, id)).distinct().reduce((a, b) -> a + " " + b).orElse("");
        return new Result(d.permit() ? "Permit" : "Deny", d.policyIds(), why);
    }
}

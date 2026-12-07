package com.nabd.hms.clinical;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.clinical.dto.DoseCalculationResponse;
import com.nabd.hms.clinical.dto.FavouriteRxSetRequest;
import com.nabd.hms.clinical.dto.FavouriteRxSetResponse;
import com.nabd.hms.clinical.dto.FavouriteRxSetUpdateRequest;
import com.nabd.hms.clinical.dto.PrescriptionResponse;
import com.nabd.hms.clinical.dto.PrescriptionUpsertRequest;
import com.nabd.hms.clinical.dto.RepeatLastRequest;
import com.nabd.hms.clinical.dto.RxValidityRulesResponse;
import com.nabd.hms.common.RequestMeta;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/v1/clinical")
public class PrescriptionController {

    private final PrescriptionService service;
    private final ClinicalReadScope scopes;

    PrescriptionController(PrescriptionService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @org.springframework.transaction.annotation.Transactional // IDC-001: caller lookup, gate and read share one pool connection
    @com.nabd.hms.shared.phiread.PhiRead("prescription")
    @GetMapping("/prescriptions/{queueEntryId}")
    @PreAuthorize("hasAuthority('clinical:view')")
    public PrescriptionResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        return service.get(scope.tenantId(), queueEntryId);
    }

    @com.nabd.hms.shared.Idempotent // CLN-009: a retried draft save after a dropped connection runs once (PATCH: only when the caller sends a UUID key)
    @PatchMapping("/prescriptions/{queueEntryId}")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public PrescriptionResponse upsert(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId,
                                        @Valid @RequestBody PrescriptionUpsertRequest req, HttpServletRequest http) {
        return service.upsert(tenantId, queueEntryId, staffId, canApprove(jwt), RequestMeta.clientIp(http), req.items(), req.teleModality());
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/prescriptions/{queueEntryId}/sign")
    // CLN-005: callers without clinical:edit (the Owner preset has view only) reach the service so they get
    // not-licensed-clinician / not-prescriber, not a bare 403; ClinicalAuthority still requires clinical:edit to sign.
    @PreAuthorize("hasAnyAuthority('clinical:edit', 'clinical:approve', 'clinical:view')")
    public PrescriptionResponse sign(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId, HttpServletRequest http) {
        return service.sign(tenantId, queueEntryId, staffId, canApprove(jwt), RequestMeta.clientIp(http));
    }

    /** CLN-033: the request of a one-warning decision. */
    @io.swagger.v3.oas.annotations.media.Schema(name = "RxAlertDecisionRequest")
    public record DecisionRequest(@jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max = 200) String warningKey,
                                  @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max = 60) String reasonCode,
                                  @jakarta.validation.constraints.Size(max = 500) String note) {
    }

    /** CLN-033: one reason on one warning of one line (same licence rule and stored form as a decision in the PATCH, which stays
     * for one release); 422 REASON_NOT_ALLOWED, 403 NOT_PRESCRIBER; Idempotency-Key makes a retried tap run once. */
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/prescriptions/{queueEntryId}/items/{itemId}/decisions")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public java.util.Map<String, Object> decide(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt,
                                                @PathVariable UUID queueEntryId, @PathVariable UUID itemId,
                                                @Valid @RequestBody DecisionRequest req, HttpServletRequest http) {
        return service.decide(tenantId, queueEntryId, itemId, staffId, canApprove(jwt), RequestMeta.clientIp(http),
                req.warningKey(), req.reasonCode(), req.note());
    }

    /** CLN-024: the validity / refill rules by drug class in effect for the clinic's region (reference data, no patient data). */
    @GetMapping("/rx-validity-rules")
    @ClinicalReadScope.NoPatientData
    @PreAuthorize("hasAuthority('clinical:view')")
    public RxValidityRulesResponse rxValidityRules(@CurrentTenant UUID tenantId) {
        return service.validityRules(tenantId);
    }

    /** CLN-005: whether the caller may sign this visit's prescription; reason is the 403 code sign would return. */
    @GetMapping("/prescriptions/{queueEntryId}/signing-authority")
    @PreAuthorize("hasAuthority('clinical:view')")
    public java.util.Map<String, Object> signingAuthority(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        scopes.requireVisit(scopes.resolve(jwt), queueEntryId);
        if (jwt.hasClaim("bg")) {
            return java.util.Map.of("canSign", false, "reason", ClinicalAuthority.BREAK_GLASS);
        }
        return service.signingAuthority(tenantId, queueEntryId, staffId, canApprove(jwt));
    }

    @org.springframework.transaction.annotation.Transactional // IDC-001: caller lookup, gate and read share one pool connection
    @com.nabd.hms.shared.phiread.PhiRead("prescription_history")
    @GetMapping("/patients/{patientId}/prescriptions")
    @PreAuthorize("hasAuthority('clinical:view')")
    public List<PrescriptionResponse> previousForPatient(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        return service.previousForPatient(scope.tenantId(), patientId);
    }

    @org.springframework.transaction.annotation.Transactional // IDC-001: caller lookup, gate and read share one pool connection
    @com.nabd.hms.shared.phiread.PhiRead("dose_calculation")
    @GetMapping("/patients/{patientId}/dose-calculator")
    @PreAuthorize("hasAuthority('clinical:view')")
    public DoseCalculationResponse calculateDose(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId,
                                                  @RequestParam BigDecimal mgPerKg) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        return service.calculateDose(scope.tenantId(), patientId, mgPerKg);
    }

    @PostMapping("/rx-sets")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public FavouriteRxSetResponse createSet(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody FavouriteRxSetRequest req,
                                             HttpServletRequest http) {
        return service.createSet(tenantId, staffId, canApprove(jwt), RequestMeta.clientIp(http), req);
    }

    @GetMapping("/rx-sets")
    @ClinicalReadScope.NoPatientData
    @PreAuthorize("hasAuthority('clinical:view')")
    public List<FavouriteRxSetResponse> listSets(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt) {
        return service.listSets(tenantId, staffId, canApprove(jwt));
    }

    /** DOC-035: owner of the set, or clinical:approve (clinic standards). */
    @PatchMapping("/rx-sets/{setId}")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public FavouriteRxSetResponse updateSet(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID setId,
                                             @Valid @RequestBody FavouriteRxSetUpdateRequest req, HttpServletRequest http) {
        return service.updateSet(tenantId, setId, staffId, canApprove(jwt), RequestMeta.clientIp(http), req);
    }

    @DeleteMapping("/rx-sets/{setId}")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public ResponseEntity<Void> deleteSet(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID setId, HttpServletRequest http) {
        service.deleteSet(tenantId, setId, staffId, canApprove(jwt), RequestMeta.clientIp(http));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/prescriptions/{queueEntryId}/apply-set/{setId}")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public PrescriptionResponse applySet(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId,
                                          @PathVariable UUID setId, HttpServletRequest http) {
        return service.applySet(tenantId, queueEntryId, setId, staffId, canApprove(jwt), RequestMeta.clientIp(http));
    }

    /** DOC-035 / DOC-R2: "Repeat last prescription" (the patient's most recent signed Rx from another visit).
     * CLN-022: optional body { sourcePrescriptionId } pins the previewed one; Idempotency-Key makes a retried tap run once.
     * T1-BUG-1: a revoked Rx is never the default source; pinning one is 409 prescription-revoked. */
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/prescriptions/{queueEntryId}/repeat-last")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public PrescriptionResponse repeatLast(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId,
                                            @Valid @RequestBody(required = false) RepeatLastRequest req, HttpServletRequest http) {
        return service.repeatLast(tenantId, queueEntryId, staffId, canApprove(jwt), RequestMeta.clientIp(http),
                req == null ? null : req.sourcePrescriptionId());
    }

    /** V1-007: the explicit permission that lets someone other than the visit's doctor record a warning decision
     * or sign (a covering doctor, a clinical lead). It is the existing `approve` action of the `clinical` module
     * in the role matrix; nothing new to seed. */
    private static boolean canApprove(Jwt jwt) {
        List<String> permissions = jwt.getClaimAsStringList("permissions");
        return permissions != null && permissions.contains(PrescriptionService.PERMISSION_CLINICAL_APPROVE);
    }
}

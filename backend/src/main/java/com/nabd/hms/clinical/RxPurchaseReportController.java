package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.RxPurchaseDtos;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/** CLN-027: "Bought last medicines?" (desk), the owner's aggregate. The doctor reads the answer in the visit summary. */
@RestController
public class RxPurchaseReportController {

    private final RxPurchaseReportService service;
    private final ClinicalReadScope scopes;

    RxPurchaseReportController(RxPurchaseReportService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    /** 200 {recordedAt}; 409 NO_CONSENT (no adherence_aid consent), 409 NOT_SIGNED; idempotent (the same answer again changes nothing). */
    @PutMapping("/v1/clinical/prescriptions/{prescriptionId}/purchase-report")
    @PreAuthorize("hasAnyAuthority('queue:edit', 'clinical:edit')")
    public RxPurchaseDtos.Recorded record(@CurrentStaff UUID staffId, @PathVariable UUID prescriptionId, @Valid @RequestBody RxPurchaseDtos.Request req,
                                          HttpServletRequest http) {
        return service.record(staffId, RequestMeta.clientIp(http), prescriptionId, req.bought(), req.where(), req.source());
    }

    /** askable false (no consent / nothing signed): the desk shows no question. */
    @org.springframework.transaction.annotation.Transactional
    @com.nabd.hms.shared.phiread.PhiRead("rx_purchase_question")
    @GetMapping("/v1/clinical/patients/{patientId}/purchase-question")
    @PreAuthorize("hasAnyAuthority('queue:edit', 'clinical:edit')")
    public RxPurchaseDtos.Question question(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId) {
        scopes.requirePatient(scopes.resolve(jwt), patientId);
        return service.question(patientId);
    }

    /** Percentages only (default: the last 90 days). No per-patient, per-prescription or per-pharmacy rows, and no export. */
    @GetMapping("/v1/clinical/purchase-reports/summary")
    @ClinicalReadScope.NoPatientData
    @PreAuthorize("hasAuthority('reports:view')")
    public RxPurchaseDtos.Aggregate aggregate(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                              @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return service.aggregate(from, to);
    }
}

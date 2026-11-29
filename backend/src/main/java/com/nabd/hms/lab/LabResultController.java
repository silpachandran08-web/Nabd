package com.nabd.hms.lab;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.lab.LabResultDtos.Detail;
import com.nabd.hms.lab.LabResultDtos.ResultsRequest;
import com.nabd.hms.lab.LabResultDtos.ResultsSaved;
import com.nabd.hms.lab.LabResultDtos.Rules;
import com.nabd.hms.lab.LabResultDtos.Sheet;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PHL-047: result entry. Behind the clinic's `lab` entitlement (LabEntitlementGuard). */
@RestController
public class LabResultController {

    private final LabResultService service;

    LabResultController(LabResultService service) {
        this.service = service;
    }

    /** Saves the typed values of one sample: flags, delta check and calculated tests come back. 409 already-validated, 422 comment-required. */
    @Idempotent
    @PutMapping("/v1/lab/samples/{id}/results")
    @PreAuthorize("hasAuthority('lab:result')")
    public ResultsSaved save(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody ResultsRequest req, HttpServletRequest http) {
        return service.save(staffId, RequestMeta.clientIp(http), id, req);
    }

    /** The entry grid of a sample; ref is the sample id or its accession number. */
    @PhiRead("lab_result_sheet")
    @GetMapping("/v1/lab/samples/{ref}/results")
    @PreAuthorize("hasAuthority('lab:result')")
    public Sheet sheet(@PathVariable String ref) {
        return service.sheet(ref);
    }

    /** One result. Without lab:result only a released one is visible; any other is 404. */
    @PhiRead("lab_result")
    @GetMapping("/v1/lab/results/{id}")
    @PreAuthorize("hasAnyAuthority('lab:view', 'lab:result')")
    public Detail detail(Authentication auth, @PathVariable UUID id) {
        return service.detail(id, auth.getAuthorities().stream().anyMatch(a -> "lab:result".equals(a.getAuthority())));
    }

    /** Delta limits, measurable range and calculation of a test; a null clears a limit. */
    @Idempotent
    @PutMapping("/v1/lab/tests/{id}/result-rules")
    @PreAuthorize("hasAuthority('lab:catalogue')")
    public Rules rules(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody Rules req, HttpServletRequest http) {
        return service.saveRules(staffId, RequestMeta.clientIp(http), id, req);
    }
}

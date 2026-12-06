package com.nabd.hms.clinical;

import com.nabd.hms.clinical.DiagnosisDtos.DiagnosesRequest;
import com.nabd.hms.clinical.DiagnosisDtos.DiagnosesResponse;
import com.nabd.hms.clinical.DiagnosisDtos.Icd10SearchResponse;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** CLN-012: ICD-10 typeahead (reference data, no patient data) and the visit's coded diagnoses. */
@RestController
@RequestMapping("/v1/clinical")
public class DiagnosisController {

    private final DiagnosisService service;

    DiagnosisController(DiagnosisService service) {
        this.service = service;
    }

    @GetMapping("/icd10/search")
    @ClinicalReadScope.NoPatientData
    @PreAuthorize("hasAuthority('clinical:view')")
    public Icd10SearchResponse search(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @RequestParam String q,
                                      @RequestParam(defaultValue = "10") int limit) {
        return service.search(tenantId, staffId, q, limit);
    }

    @PutMapping("/icd10/favourites/{code}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('clinical:edit')")
    public void star(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable String code) {
        service.setFavourite(tenantId, staffId, code, true);
    }

    @DeleteMapping("/icd10/favourites/{code}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('clinical:edit')")
    public void unstar(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable String code) {
        service.setFavourite(tenantId, staffId, code, false);
    }

    @com.nabd.hms.shared.Idempotent
    @PutMapping("/visits/{queueEntryId}/diagnoses")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public DiagnosesResponse replace(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID queueEntryId,
                                     @Valid @RequestBody DiagnosesRequest req) {
        return service.replace(tenantId, staffId, queueEntryId, req);
    }
}

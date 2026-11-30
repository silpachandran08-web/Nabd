package com.nabd.hms.lab;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.lab.LabValidationDtos.AmendmentRequest;
import com.nabd.hms.lab.LabValidationDtos.Amended;
import com.nabd.hms.lab.LabValidationDtos.Queue;
import com.nabd.hms.lab.LabValidationDtos.Validated;
import com.nabd.hms.lab.LabValidationDtos.ValidationRequest;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PHL-048: pathologist validation and amendment. Behind the clinic's `lab` entitlement (LabEntitlementGuard). */
@RestController
public class LabValidationController {

    private final LabValidationService service;

    LabValidationController(LabValidationService service) {
        this.service = service;
    }

    /**
     * Samples with results awaiting validation: flags, delta, critical and the QC status of each analyte. view=released lists the
     * results released in the last 7 days instead, the ones that can be amended.
     */
    @PhiRead("lab_validation_list")
    @GetMapping("/v1/lab/validation")
    @PreAuthorize("hasAuthority('lab:validate')")
    public Queue queue(@CurrentStaff UUID staffId, @RequestParam(defaultValue = "pending") String view) {
        return service.queue(staffId, "released".equals(view));
    }

    /** Validates and releases results of a sample after the PIN step-up. 403 same-user-validation, 409 qc-failed, 422 pin-invalid. */
    @Idempotent
    @PostMapping("/v1/lab/samples/{id}/validation")
    @PreAuthorize("hasAuthority('lab:validate')")
    public Validated validate(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody ValidationRequest req, HttpServletRequest http) {
        return service.validate(staffId, RequestMeta.clientIp(http), id, req);
    }

    /** Amends a released result as version n+1 with a reason after the PIN step-up; version n is kept. 409 not-released, 422 pin-invalid. */
    @Idempotent
    @PostMapping("/v1/lab/results/{id}/amendments")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('lab:validate')")
    public Amended amend(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody AmendmentRequest req, HttpServletRequest http) {
        return service.amend(staffId, RequestMeta.clientIp(http), id, req);
    }
}

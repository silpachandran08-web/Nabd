package com.nabd.hms.lab;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.lab.LabWalkInDtos.PatientMatches;
import com.nabd.hms.lab.LabWalkInDtos.ReferrerHits;
import com.nabd.hms.lab.LabWalkInDtos.WalkInPlaced;
import com.nabd.hms.lab.LabWalkInDtos.WalkInRequest;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PHL-057: the lab front desk (lab:register, behind the `lab` entitlement like all of /v1/lab). */
@RestController
public class LabWalkInController {

    private final LabWalkInService service;

    LabWalkInController(LabWalkInService service) {
        this.service = service;
    }

    /** 409 duplicate-test-in-order (a test alone and in a panel), 409 possible-duplicate-patient, 422 test-inactive, 422 payment-mismatch. */
    @Idempotent
    @PostMapping("/v1/lab/walk-ins")
    @PreAuthorize("hasAuthority('lab:register')")
    public ResponseEntity<WalkInPlaced> register(@CurrentStaff UUID staffId, @Valid @RequestBody WalkInRequest req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.register(staffId, RequestMeta.clientIp(http), req));
    }

    /** Returning patients on a phone (at most 5). */
    @PhiRead(value = "lab_walk_in_patient_list", key = "id")
    @GetMapping("/v1/lab/walk-ins/patients")
    @PreAuthorize("hasAuthority('lab:register')")
    public PatientMatches patients(@RequestParam String phone) {
        return service.patientsByPhone(phone);
    }

    /** Referring doctors whose name or registration number starts with q. */
    @GetMapping("/v1/lab/referring-doctors")
    @PreAuthorize("hasAuthority('lab:register')")
    public ReferrerHits referrers(@RequestParam(required = false) String q) {
        return service.referrers(q);
    }
}

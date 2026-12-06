package com.nabd.hms.pharmacy;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.pharmacy.dto.VerificationDtos;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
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
import java.util.UUID;

/** PHL-017: the pharmacist's verification before dispensing (In-house mode only: a hybrid one-shelf clinic has no licensed pharmacist, CEO-27). */
@RestController
@RequestMapping("/v1/pharmacy")
public class PharmacyVerificationController {

    private final PharmacyVerificationService service;

    PharmacyVerificationController(PharmacyVerificationService service) {
        this.service = service;
    }

    /** The alerts of the items about to be dispensed; records nothing. */
    @PostMapping("/worklist/{id}/verification/check")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:verify')")
    public VerificationDtos.Check check(@PathVariable UUID id, @Valid @RequestBody VerificationDtos.CheckRequest req) {
        return service.check(id, req);
    }

    /** Runs the checks and records the pharmacist's decision per line. 422 override-reason-required when an alert is not overridden with a reason. */
    @Idempotent
    @PostMapping("/worklist/{id}/verification")
    @com.nabd.hms.organization.api.RequiresEntitlement("pharmacy_inhouse")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:verify')")
    public VerificationDtos.Result verify(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody VerificationDtos.Request req, HttpServletRequest http) {
        return service.verify(id, UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req);
    }

    /** The calling prescriber's in-app list of lines a pharmacist refused. */
    @GetMapping("/verification/refusals")
    @RequiresPharmacyMode(PharmacyMode.EXTERNAL) // the prescriber's own list, any mode
    @PreAuthorize("hasAuthority('clinical:view')")
    public List<VerificationDtos.Refusal> refusals(@AuthenticationPrincipal Jwt jwt) {
        return service.refusals(UUID.fromString(jwt.getSubject()));
    }
}

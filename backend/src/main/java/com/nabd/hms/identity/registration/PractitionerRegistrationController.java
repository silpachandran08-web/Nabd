package com.nabd.hms.identity.registration;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.identity.registration.PractitionerDtos.AddRequest;
import com.nabd.hms.identity.registration.PractitionerDtos.Added;
import com.nabd.hms.identity.registration.PractitionerDtos.BackfillResult;
import com.nabd.hms.identity.registration.PractitionerDtos.LinkRequest;
import com.nabd.hms.identity.registration.PractitionerDtos.Linked;
import com.nabd.hms.identity.registration.PractitionerDtos.StaffRegistrations;
import com.nabd.hms.identity.registration.PractitionerDtos.VerifyRequest;
import com.nabd.hms.identity.registration.PractitionerDtos.Verified;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * IDC-037: a doctor's council registrations, verified once and shown to every facility. A doctor acts for herself; staff:edit acts for any
 * staff member of the clinic. The operator's document review is on /v1/platform (operator tokens open nothing else).
 */
@RestController
class PractitionerRegistrationController {

    private final PractitionerRegistrationService service;

    PractitionerRegistrationController(PractitionerRegistrationService service) {
        this.service = service;
    }

    /** Links a staff member to her Practitioner, creating it once. Idempotent. */
    @PostMapping("/v1/identity/practitioners")
    @PreAuthorize("isAuthenticated()")
    Linked link(@CurrentStaff UUID staffId, Authentication auth, @Valid @RequestBody LinkRequest req, HttpServletRequest http) {
        return service.link(staffId, admin(auth), req.staffId(), RequestMeta.clientIp(http));
    }

    /** 201 {registrationId, status}; 409 registration-exists when another doctor holds the number. */
    @PostMapping("/v1/identity/practitioners/{id}/registrations")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.CREATED)
    Added add(@CurrentStaff UUID staffId, Authentication auth, @PathVariable UUID id, @Valid @RequestBody AddRequest req, HttpServletRequest http) {
        return service.add(staffId, admin(auth), id, req, RequestMeta.clientIp(http));
    }

    /** 200 {registrationId, method, verifiedAt}; 422 registry-mismatch when the registry does not know the number or has no online check. */
    @PostMapping("/v1/identity/registrations/{id}/verify")
    @PreAuthorize("hasAuthority('staff:edit')")
    Verified verify(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody VerifyRequest req, HttpServletRequest http) {
        return service.verifyViaRegistry(staffId, req.method(), id, RequestMeta.clientIp(http));
    }

    @GetMapping("/v1/identity/staff-registrations")
    @PreAuthorize("hasAuthority('staff:view')")
    List<StaffRegistrations> staffRegistrations() {
        return service.staffRegistrations();
    }

    /** Creates Practitioners and pending registrations from the numbers already on staff rows. dryRun (the default) only counts. */
    @PostMapping("/v1/identity/practitioners/backfill")
    @PreAuthorize("hasAuthority('staff:edit')")
    BackfillResult backfill(@CurrentStaff UUID staffId, @RequestParam(defaultValue = "true") boolean dryRun, HttpServletRequest http) {
        return service.backfill(dryRun, staffId, RequestMeta.clientIp(http));
    }

    private static boolean admin(Authentication auth) {
        return auth.getAuthorities().stream().anyMatch(a -> "staff:edit".equals(a.getAuthority()));
    }
}

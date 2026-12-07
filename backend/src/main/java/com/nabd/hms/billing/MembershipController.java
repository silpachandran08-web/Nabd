package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.Memberships;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** FIN-031: membership plans, enrolments and per-member usage. */
@RestController
class MembershipController {

    private final MembershipService service;

    MembershipController(MembershipService service) {
        this.service = service;
    }

    @GetMapping("/v1/memberships/plans")
    @PreAuthorize("hasAuthority('packages:view')")
    Memberships.PlanList plans(@CurrentTenant UUID tenantId) {
        return service.plans(tenantId);
    }

    @Idempotent
    @PostMapping("/v1/memberships/plans")
    @PreAuthorize("hasAuthority('packages:create')")
    ResponseEntity<Memberships.Plan> createPlan(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @Valid @RequestBody Memberships.PlanRequest req,
                                                HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.createPlan(tenantId, staffId, RequestMeta.clientIp(http), req));
    }

    /** Needs counsel's wording-review reference of the clinic's market (422 WORDING_REVIEW_REQUIRED without it). */
    @PostMapping("/v1/memberships/plans/{id}/on-sale")
    @PreAuthorize("hasAuthority('packages:edit')")
    Memberships.Plan putOnSale(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id,
                               @Valid @RequestBody Memberships.OnSaleRequest req, HttpServletRequest http) {
        return service.putOnSale(tenantId, staffId, RequestMeta.clientIp(http), id, req);
    }

    @Idempotent
    @PostMapping("/v1/memberships/enrolments")
    @PreAuthorize("hasAuthority('packages:create')")
    ResponseEntity<Memberships.Enrolment> enrol(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @Valid @RequestBody Memberships.EnrolRequest req,
                                                HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.enrol(tenantId, staffId, RequestMeta.clientIp(http), req));
    }

    @GetMapping("/v1/memberships/enrolments/{id}/usage")
    @PreAuthorize("hasAuthority('packages:view')")
    Memberships.Usage usage(@CurrentTenant UUID tenantId, @PathVariable UUID id) {
        return service.usage(tenantId, id);
    }
}

package com.nabd.hms.lab;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.lab.LabCollectionDtos.CollectionPlan;
import com.nabd.hms.lab.LabCollectionDtos.CollectionRequest;
import com.nabd.hms.lab.LabCollectionDtos.CollectionResponse;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * PHL-045: sample collection. All endpoints require the clinic's `lab` entitlement (LabEntitlementGuard) and lab:collect permission.
 */
@RestController
public class LabCollectionController {

    private final LabCollectionService service;

    LabCollectionController(LabCollectionService service) {
        this.service = service;
    }

    /** Collect samples for an order. 404 order not found, 409 already-collected. */
    @Idempotent
    @PostMapping("/v1/lab/orders/{id}/collections")
    @PreAuthorize("hasAuthority('lab:collect')")
    public ResponseEntity<CollectionResponse> collect(@AuthenticationPrincipal Jwt jwt, @CurrentStaff UUID staffId,
                                                      @PathVariable UUID id, @Valid @RequestBody CollectionRequest req,
                                                      jakarta.servlet.http.HttpServletRequest http) {
        CollectionResponse resp = service.collect(id, staffId, RequestMeta.clientIp(http), req);
        return ResponseEntity.status(HttpStatus.CREATED).body(resp);
    }

    /** The proposed containers in order of draw for an order. 404 order, 409 already-collected or cancelled. */
    @PhiRead("lab_collection_plan")
    @GetMapping("/v1/lab/orders/{id}/collection-plan")
    @PreAuthorize("hasAuthority('lab:collect')")
    public CollectionPlan plan(@PathVariable UUID id) {
        return service.plan(id);
    }

    /** Get a sample label as PDF. 404 sample not found. */
    @GetMapping("/v1/lab/samples/{accession}/label")
    @PreAuthorize("hasAuthority('lab:collect')")
    public ResponseEntity<byte[]> label(@AuthenticationPrincipal Jwt jwt, @PathVariable String accession) {
        byte[] pdf = service.sampleLabel(accession);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).cacheControl(CacheControl.noStore())
                .header("Content-Disposition", "inline; filename=\"sample-label.pdf\"").body(pdf);
    }
}

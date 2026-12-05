package com.nabd.hms.lab;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.lab.LabBenchDtos.Manifest;
import com.nabd.hms.lab.LabBenchDtos.ManifestRequest;
import com.nabd.hms.lab.LabBenchDtos.ReceiptRequest;
import com.nabd.hms.lab.LabBenchDtos.ReceiptResponse;
import com.nabd.hms.lab.LabBenchDtos.RecollectionTasks;
import com.nabd.hms.lab.LabBenchDtos.RejectRequest;
import com.nabd.hms.lab.LabBenchDtos.RejectResponse;
import com.nabd.hms.lab.LabBenchDtos.Timeline;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PHL-046: bench receipt, manifests, rejection and the sample timeline. The lab entitlement guard covers /v1/lab/**. */
@RestController
public class LabBenchController {

    private final LabBenchService service;

    LabBenchController(LabBenchService service) {
        this.service = service;
    }

    /** Receive samples at the bench (batch). 404 manifest. */
    @Idempotent
    @PostMapping("/v1/lab/samples/receipts")
    @PreAuthorize("hasAuthority('lab:collect')")
    public ReceiptResponse receive(@CurrentStaff UUID staffId, @Valid @RequestBody ReceiptRequest req, HttpServletRequest http) {
        return service.receive(staffId, RequestMeta.clientIp(http), req);
    }

    /** A collection centre's batch leaves under a manifest. 400 unknown accession, 409 sample not just collected. */
    @Idempotent
    @PostMapping("/v1/lab/manifests")
    @PreAuthorize("hasAuthority('lab:collect')")
    public ResponseEntity<Manifest> manifest(@CurrentStaff UUID staffId, @Valid @RequestBody ManifestRequest req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.createManifest(staffId, RequestMeta.clientIp(http), req));
    }

    /** Reject a sample with a reason; its tests return to 'to collect'. 404 sample, 409 already-processed. */
    @Idempotent
    @PostMapping("/v1/lab/samples/{id}/reject")
    @PreAuthorize("hasAuthority('lab:result')")
    public RejectResponse reject(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody RejectRequest req, HttpServletRequest http) {
        return service.reject(id, staffId, RequestMeta.clientIp(http), req);
    }

    /** The manifests not yet fully received. */
    @GetMapping("/v1/lab/manifests")
    @PreAuthorize("hasAuthority('lab:collect')")
    public LabBenchDtos.Manifests manifests() {
        return service.openManifests();
    }

    /** The sample's status changes, oldest first; ref is the sample id or its accession. 404 sample. */
    @GetMapping("/v1/lab/samples/{ref}/events")
    @PreAuthorize("hasAuthority('lab:view')")
    public Timeline timeline(@PathVariable String ref) {
        return service.timeline(ref);
    }

    /** The collecting desk's recollection tasks (open by default). */
    @GetMapping("/v1/lab/recollection-tasks")
    @PreAuthorize("hasAuthority('lab:collect')")
    public RecollectionTasks tasks(@RequestParam(defaultValue = "open") String status) {
        return service.tasks(status);
    }
}

package com.nabd.hms.pharmacy;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.pharmacy.dto.SyncConflictDtos;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PHL-037: the review inbox of offline-sync conflicts. Item codes, quantities and prices only: no patient data. */
@RestController
public class SyncConflictController {

    private final SyncConflictService service;

    SyncConflictController(SyncConflictService service) {
        this.service = service;
    }

    /** status = open (default) | resolved | all; newest first; openCount is the inbox badge. */
    @GetMapping("/v1/pharmacy/sync/conflicts")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:edit')")
    public SyncConflictDtos.Page list(@RequestParam(required = false) String status, @RequestParam(required = false) String cursor,
                                      @RequestParam(defaultValue = "50") int limit) {
        return service.list(status, cursor, limit);
    }

    /** Idempotent: repeating the same resolution returns the conflict; another resolution on a resolved one is 409 already-resolved. */
    @PostMapping("/v1/pharmacy/sync/conflicts/{id}/resolve")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:edit')")
    public SyncConflictDtos.Conflict resolve(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody SyncConflictDtos.ResolveRequest req,
                                            HttpServletRequest http) {
        return service.resolve(staffId, RequestMeta.clientIp(http), id, req);
    }
}

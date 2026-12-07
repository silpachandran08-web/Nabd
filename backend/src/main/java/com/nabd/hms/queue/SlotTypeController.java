package com.nabd.hms.queue;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.queue.dto.SlotTypeDtos.*;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** ACC-014. shortcut: scheduling:configure from the spec is not a permission yet; setup:edit (the working-hours writer) is used until the owner decides. */
@RestController
public class SlotTypeController {

    private final SlotTypeService service;

    SlotTypeController(SlotTypeService service) {
        this.service = service;
    }

    @PostMapping("/v1/slot-types")
    @PreAuthorize("hasAuthority('setup:edit')")
    public ResponseEntity<SlotTypeCreated> create(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @Valid @RequestBody SlotTypeWrite req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(new SlotTypeCreated(service.create(tenantId, staffId, req)));
    }

    @GetMapping("/v1/slot-types")
    @PreAuthorize("hasAuthority('queue:view')")
    public List<SlotTypeResponse> list(@CurrentTenant UUID tenantId) {
        return service.list(tenantId);
    }

    @PutMapping("/v1/doctors/{id}/working-hours/{hoursId}/slot-type-rules")
    @PreAuthorize("hasAuthority('setup:edit')")
    public List<RuleResponse> replaceRules(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id, @PathVariable UUID hoursId,
                                           @Valid @RequestBody RulesWrite req) {
        return service.replaceRules(tenantId, staffId, id, hoursId, req);
    }

    @PutMapping("/v1/doctors/{id}/directory-profile")
    @PreAuthorize("hasAuthority('setup:edit')")
    public ProfileResponse updateProfile(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody ProfileWrite req) {
        return service.updateProfile(tenantId, staffId, id, req);
    }

    @GetMapping("/v1/doctors")
    @PreAuthorize("hasAuthority('queue:view')")
    public DoctorList doctors(@CurrentTenant UUID tenantId, @RequestParam(required = false) String specialty,
                              @RequestParam(required = false) String language, @RequestParam(required = false) String slotType) {
        return service.doctors(tenantId, specialty, language, slotType);
    }
}

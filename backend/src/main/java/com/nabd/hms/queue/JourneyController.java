package com.nabd.hms.queue;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.queue.dto.JourneyDtos.*;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** ACC-020. shortcut: scheduling:configure from the spec is not a permission yet; setup:edit (as the other ACC scheduling setup) writes templates until the owner decides. */
@RestController
class JourneyController {

    private final JourneyService service;

    JourneyController(JourneyService service) {
        this.service = service;
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/v1/journey-templates")
    @PreAuthorize("hasAuthority('setup:edit')")
    ResponseEntity<TemplateCreated> create(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @Valid @RequestBody TemplateWrite req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(tenantId, staffId, req));
    }

    @GetMapping("/v1/journey-templates")
    @PreAuthorize("hasAuthority('queue:view')")
    List<TemplateResponse> list(@CurrentTenant UUID tenantId) {
        return service.list(tenantId);
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/v1/queue/{id}/journey")
    @PreAuthorize("hasAuthority('queue:edit')")
    JourneyView start(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody AttachRequest req) {
        return service.attach(tenantId, staffId, id, req.templateId());
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/v1/queue/{id}/complete-station")
    @PreAuthorize("hasAuthority('queue:edit')")
    CompleteResponse completeStation(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody CompleteRequest req) {
        return service.completeStation(tenantId, staffId, id, req.expectedStatus());
    }

    @GetMapping("/v1/encounters/{id}/journey")
    @PreAuthorize("hasAuthority('queue:view')")
    JourneyView journey(@CurrentTenant UUID tenantId, @PathVariable UUID id) {
        return service.view(tenantId, id);
    }
}

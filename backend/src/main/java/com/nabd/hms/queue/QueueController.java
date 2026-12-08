package com.nabd.hms.queue;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.queue.dto.CheckInRequest;
import com.nabd.hms.queue.dto.QueueEntryResponse;
import com.nabd.hms.queue.dto.QueueReorderRequest;
import com.nabd.hms.queue.dto.QueueStatusUpdateRequest;
import com.nabd.hms.queue.dto.TransferRequest;
import com.nabd.hms.queue.dto.TransferResponse;
import com.nabd.hms.queue.dto.WaitEstimateResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/v1/queue")
public class QueueController {

    private final QueueService service;

    private final CallOrderService callOrder;

    QueueController(QueueService service, CallOrderService callOrder) {
        this.service = service;
        this.callOrder = callOrder;
    }

    /** ACC-012: the next patient by the session's walk-in rule; compare-and-set on the status, 409 when the head changed. */
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/doctors/{doctorId}/call-next")
    @PreAuthorize("hasAuthority('queue:edit')")
    public com.nabd.hms.queue.dto.CallNextResponse callNext(@CurrentStaff UUID staffId, @PathVariable UUID doctorId,
                                                            @Valid @RequestBody(required = false) com.nabd.hms.queue.dto.CallNextRequest req) {
        return callOrder.callNext(staffId, doctorId, req == null ? null : req.expectedHeadId());
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/check-in")
    @PreAuthorize("hasAuthority('queue:create')")
    public ResponseEntity<QueueEntryResponse> checkIn(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @Valid @RequestBody CheckInRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(callOrder.annotate(List.of(service.checkIn(tenantId, staffId, req))).get(0)); // ACC-003: check-in commits (releasing the doctor-day lock) before the ETA/placement read
    }

    @GetMapping
    @PreAuthorize("hasAuthority('queue:view')")
    public List<QueueEntryResponse> list(@CurrentTenant UUID tenantId,
                                          @RequestParam(required = false) UUID doctorId,
                                          @RequestParam(required = false) UUID departmentId,
                                          @RequestParam(required = false) LocalDate date,
                                          @RequestParam(defaultValue = "false") boolean priority) {
        var rows = service.list(tenantId, doctorId, departmentId, date, priority);
        return priority ? rows : callOrder.annotate(rows); // ACC-012: position and why-here per doctor and day
    }

    @com.nabd.hms.shared.Idempotent // COM-013: PATCH is exactly-once only when the caller sends a UUID Idempotency-Key
    @PatchMapping("/{id}/status")
    @PreAuthorize("hasAuthority('queue:edit')")
    public QueueEntryResponse updateStatus(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id,
                                            @Valid @RequestBody QueueStatusUpdateRequest req) {
        // optional (null = not checked), but a blank value is a malformed compare-and-set, not a stale one (400, not 409); in code, not the schema, so the contract does not change
        if (req.expectedStatus() != null && req.expectedStatus().isBlank()) {
            throw new com.nabd.hms.common.ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "validation", "Validation failed", "expectedStatus must not be blank");
        }
        return service.updateStatus(tenantId, staffId, id, req);
    }

    @PostMapping("/{id}/transfer")
    @PreAuthorize("hasAuthority('queue:edit')")
    public TransferResponse transfer(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id,
                                      @Valid @RequestBody TransferRequest req) {
        return service.transfer(tenantId, staffId, id, req);
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/{id}/extend")
    @PreAuthorize("hasAuthority('queue:edit')")
    public com.nabd.hms.queue.dto.ConsultExtendResponse extend(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id,
                                                         @Valid @RequestBody com.nabd.hms.queue.dto.ConsultExtendRequest req) {
        if (!java.util.Set.of(5, 10, 15).contains(req.minutes())) {
            throw new com.nabd.hms.common.ApiException(HttpStatus.BAD_REQUEST, "invalid-extension", "Invalid extension", "Minutes must be 5, 10 or 15.");
        }
        return service.extend(tenantId, staffId, id, req.minutes());
    }

    @PostMapping("/{id}/reorder")
    @PreAuthorize("hasAuthority('queue:edit')")
    public QueueEntryResponse reorder(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id,
                                       @Valid @RequestBody QueueReorderRequest req) {
        return service.reorder(tenantId, staffId, id, req);
    }

    @PostMapping("/{id}/priority/acknowledge")
    @PreAuthorize("hasAuthority('queue:edit')")
    public QueueEntryResponse acknowledgePriority(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @PathVariable UUID id) {
        return service.acknowledgePriority(tenantId, staffId, id);
    }

    @GetMapping("/wait-estimate")
    @PreAuthorize("hasAuthority('queue:view')")
    public WaitEstimateResponse waitEstimate(@CurrentTenant UUID tenantId, @RequestParam UUID doctorId) {
        return service.waitEstimate(tenantId, doctorId);
    }
}

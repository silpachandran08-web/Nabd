package com.nabd.hms.nursing;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** CLN-017: nursing tasks. The doctor creates (nursing:create or clinical:edit); the nurse acts (nursing:edit); both read their own lists. */
@RestController
@RequestMapping("/v1/nursing/tasks")
public class NursingTaskController {

    public record CompleteRequest(String note) {}

    public record DeclineRequest(String reason) {}

    private final NursingTaskService service;

    NursingTaskController(NursingTaskService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping
    @PreAuthorize("hasAnyAuthority('nursing:create','clinical:edit')")
    public ResponseEntity<Map<String, Object>> create(@CurrentTenant UUID tenantId, @CurrentStaff UUID staff, HttpServletRequest http, @jakarta.validation.Valid @RequestBody NursingTaskService.CreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(tenantId, staff, RequestMeta.clientIp(http), body));
    }

    @Idempotent
    @PostMapping("/{id}/acknowledge")
    @PreAuthorize("hasAuthority('nursing:edit')")
    public Map<String, Object> acknowledge(@CurrentTenant UUID tenantId, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id) {
        return service.acknowledge(tenantId, staff, RequestMeta.clientIp(http), id);
    }

    @Idempotent
    @PostMapping("/{id}/complete")
    @PreAuthorize("hasAuthority('nursing:edit')")
    public Map<String, Object> complete(@CurrentTenant UUID tenantId, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody(required = false) CompleteRequest body) {
        return service.complete(tenantId, staff, RequestMeta.clientIp(http), id, body == null ? null : body.note());
    }

    @Idempotent
    @PostMapping("/{id}/decline")
    @PreAuthorize("hasAuthority('nursing:edit')")
    public Map<String, Object> decline(@CurrentTenant UUID tenantId, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody DeclineRequest body) {
        return service.decline(tenantId, staff, RequestMeta.clientIp(http), id, body.reason());
    }

    @GetMapping
    @PreAuthorize("hasAnyAuthority('nursing:view','clinical:view')")
    public NursingTaskService.Page list(@CurrentTenant UUID tenantId, @CurrentStaff UUID staff, @RequestParam(defaultValue = "mine") String view,
                                        @RequestParam(required = false) String status, @RequestParam(required = false) UUID queueEntryId,
                                        @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "50") int limit) {
        return service.list(tenantId, staff, view, status, queueEntryId, cursor, limit);
    }
}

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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * CLN-016: the nurse's clinical inbox (nursing:view reads, nursing:edit acts) and its routing rules (clinical:approve: the owner / CSO).
 * The conversation itself (messages, window) is read from the existing /v1/inbox/threads/{conversationRef}/messages.
 */
@RestController
@RequestMapping("/v1/nursing/clinical-inbox")
public class ClinicalInboxController {

    public record ReplyRequest(UUID templateId, String text) {}

    public record ForwardRequest(UUID doctorId) {}

    private final ClinicalInboxService service;

    ClinicalInboxController(ClinicalInboxService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('nursing:view')")
    public ClinicalInboxService.Page list(@RequestParam(defaultValue = "open") String status, @RequestParam(required = false) String cursor,
                                          @RequestParam(defaultValue = "50") int limit) {
        return service.list(status, cursor, limit);
    }

    @Idempotent
    @PostMapping("/{id}/reply")
    @PreAuthorize("hasAuthority('nursing:edit')")
    public ResponseEntity<Map<String, Object>> reply(@CurrentTenant UUID tenantId, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id,
                                                     @RequestHeader(value = "Idempotency-Key", required = false) String key, @jakarta.validation.Valid @RequestBody ReplyRequest body) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(service.reply(tenantId, id, staff, RequestMeta.clientIp(http), body.templateId(), body.text(), key));
    }

    @Idempotent
    @PostMapping("/{id}/forward")
    @PreAuthorize("hasAuthority('nursing:edit')")
    public Map<String, Object> forward(@CurrentTenant UUID tenantId, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody ForwardRequest body) {
        if (body.doctorId() == null) throw new com.nabd.hms.common.ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "doctorId is required.");
        return service.forward(tenantId, id, staff, RequestMeta.clientIp(http), body.doctorId());
    }

    @GetMapping("/rules")
    @PreAuthorize("hasAuthority('nursing:view')")
    public ClinicalInboxService.RulesView rules() {
        return service.rules();
    }

    @Idempotent
    @PutMapping("/rules")
    @PreAuthorize("hasAuthority('clinical:approve')")
    public ClinicalInboxService.RulesView saveRules(@CurrentTenant UUID tenantId, @CurrentStaff UUID staff, HttpServletRequest http, @jakarta.validation.Valid @RequestBody ClinicalInboxService.RulesView body) {
        return service.saveRules(tenantId, staff, RequestMeta.clientIp(http), body);
    }
}

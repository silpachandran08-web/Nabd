package com.nabd.hms.engagement;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.engagement.dto.ComplaintDtos;
import com.nabd.hms.shared.Idempotent;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * COM-058: the clinic's complaints queue. The spec's engagement:complaints.view / .edit permissions do not exist in the RBAC matrix; the inbox module
 * (owner and receptionist) is where a patient's message is handled, so view = inbox:view and every step = inbox:edit (decision in the story report).
 */
@RestController
class ComplaintController {

    @Schema(name = "Com058ComplaintCreate")
    record CreateBody(UUID patientId, @NotBlank String category, @NotBlank String channel, @Size(max = ComplaintService.MAX_TEXT) String description) {
    }

    @Schema(name = "Com058ComplaintEscalate")
    record EscalateBody(@NotNull @Min(2) @Max(3) Integer toLevel, @NotBlank @Size(max = 500) String reason) {
    }

    @Schema(name = "Com058ComplaintResolve")
    record ResolveBody(@NotBlank @Size(max = ComplaintService.MAX_TEXT) String resolutionNote, boolean notifyPatient) {
    }

    private final ComplaintService service;

    ComplaintController(ComplaintService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/v1/complaints")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('inbox:edit')")
    ComplaintDtos.Created create(@CurrentStaff UUID staffId, HttpServletRequest http, @Valid @RequestBody CreateBody b) {
        return service.createAtDesk(staffId, RequestMeta.clientIp(http), b.patientId(), b.category(), b.channel(), b.description());
    }

    @GetMapping("/v1/complaints")
    @PreAuthorize("hasAuthority('inbox:view')")
    ComplaintDtos.Page list(@RequestParam(required = false) String status, @RequestParam(required = false) Integer level, @RequestParam(required = false) String cursor) {
        return service.list(status, level, cursor);
    }

    @GetMapping("/v1/complaints/{id}")
    @PreAuthorize("hasAuthority('inbox:view')")
    ComplaintDtos.Detail detail(@PathVariable UUID id) {
        return service.detail(id);
    }

    @Idempotent
    @PostMapping("/v1/complaints/{id}/acknowledge")
    @PreAuthorize("hasAuthority('inbox:edit')")
    ComplaintDtos.Item acknowledge(@CurrentStaff UUID staffId, HttpServletRequest http, @PathVariable UUID id) {
        return service.acknowledge(staffId, RequestMeta.clientIp(http), id);
    }

    @Idempotent
    @PostMapping("/v1/complaints/{id}/escalate")
    @PreAuthorize("hasAuthority('inbox:edit')")
    ComplaintDtos.Item escalate(@CurrentStaff UUID staffId, HttpServletRequest http, @PathVariable UUID id, @Valid @RequestBody EscalateBody b) {
        return service.escalate(staffId, RequestMeta.clientIp(http), id, b.toLevel(), b.reason());
    }

    @Idempotent
    @PostMapping("/v1/complaints/{id}/resolve")
    @PreAuthorize("hasAuthority('inbox:edit')")
    ComplaintDtos.Item resolve(@CurrentStaff UUID staffId, HttpServletRequest http, @PathVariable UUID id, @Valid @RequestBody ResolveBody b) {
        return service.resolve(staffId, RequestMeta.clientIp(http), id, b.resolutionNote(), b.notifyPatient());
    }
}

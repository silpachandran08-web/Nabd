package com.nabd.hms.shared.auditview;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PLT-040: the Owner's audit screen (Compliance). The Owner role holds compliance:view and compliance:export; no other preset does. */
@RestController
@RequestMapping("/v1/audit")
class AuditTrailController {

    @Schema(name = "AuditActor")
    record Actor(UUID id, String name, String role) {
    }

    @Schema(name = "AuditTrailItem")
    record Item(Instant at, String kind, Actor actor, String action, String resourceType, UUID resourceId, UUID patientId, String patientName,
                String purpose, String ip) {
    }

    @Schema(name = "AuditTrailResponse")
    record Response(List<Item> items, String nextCursor) {
    }

    @Schema(name = "AuditExportFilters")
    record ExportFilters(UUID patientId, UUID actorId, String kind, String action, Instant from, Instant to) {
    }

    @Schema(name = "AuditExportRequest")
    record ExportRequest(ExportFilters filters, String format) {
    }

    @Schema(name = "AuditExportAccepted")
    record ExportAccepted(UUID exportId) {
    }

    @Schema(name = "AuditExportResponse")
    record ExportResponse(UUID exportId, String status, int rowCount, Instant createdAt, Instant expiresAt, String csv) {
    }

    private final AuditTrailService service;

    AuditTrailController(AuditTrailService service) {
        this.service = service;
    }

    @GetMapping("/events")
    @PreAuthorize("hasAuthority('compliance:view')")
    Response events(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) UUID patientId, @RequestParam(required = false) UUID actorId,
                    @RequestParam(required = false) String kind, @RequestParam(required = false) String action,
                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
                    @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "50") int limit, HttpServletRequest http) {
        return response(service.search(jwt, new AuditTrailService.Filters(patientId, actorId, kind, action, from, to), cursor, limit, RequestMeta.clientIp(http)));
    }

    // the owner opening one patient's history is itself a read of that patient (recorded by PhiReadCapture, purpose directory)
    @GetMapping("/patients/{patientId}/access-history")
    @PreAuthorize("hasAuthority('compliance:view')")
    @PhiRead(value = "access_history", purpose = "directory")
    Response accessHistory(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId,
                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
                           @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "50") int limit, HttpServletRequest http) {
        return response(service.patientHistory(jwt, patientId, from, to, cursor, limit, RequestMeta.clientIp(http)));
    }

    @Idempotent
    @PostMapping("/exports")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('compliance:export')")
    ExportAccepted export(@AuthenticationPrincipal Jwt jwt, @jakarta.validation.Valid @RequestBody ExportRequest req, HttpServletRequest http) {
        ExportFilters f = req.filters() == null ? new ExportFilters(null, null, null, null, null, null) : req.filters();
        return new ExportAccepted(service.export(jwt, new AuditTrailService.Filters(f.patientId(), f.actorId(), f.kind(), f.action(), f.from(), f.to()),
                req.format(), RequestMeta.clientIp(http)));
    }

    @GetMapping("/exports/{id}")
    @PreAuthorize("hasAuthority('compliance:export')")
    ExportResponse download(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, HttpServletRequest http) {
        AuditTrailRepository.Export e = service.download(jwt, id, RequestMeta.clientIp(http));
        return new ExportResponse(e.id(), "ready", e.rowCount(), e.createdAt(), e.expiresAt(), e.csv());
    }

    private static Response response(AuditTrailService.Page p) {
        return new Response(p.rows().stream().map(r -> new Item(r.at(), r.kind(), new Actor(r.actorId(), r.actorName(), r.actorRole()), r.action(),
                r.resourceType(), r.resourceId(), r.patientId(), r.patientName(), r.purpose(), r.ip())).toList(), p.nextCursor());
    }
}

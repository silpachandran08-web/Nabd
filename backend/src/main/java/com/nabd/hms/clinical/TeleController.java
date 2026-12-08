package com.nabd.hms.clinical;

import com.nabd.hms.clinical.TeleDtos.ChecksRequest;
import com.nabd.hms.clinical.TeleDtos.ChecksResponse;
import com.nabd.hms.clinical.TeleDtos.LinkResponse;
import com.nabd.hms.clinical.TeleDtos.RoomResponse;
import com.nabd.hms.clinical.TeleDtos.SessionView;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.common.RequestMeta;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** CLN-059: the doctor's side of a teleconsult (the visit's doctor, or a clinician with approval rights, with an in-date licence). */
@RestController
@RequestMapping("/v1/clinical/teleconsults")
class TeleController {

    private final TeleService service;
    private final ClinicalReadScope scopes;

    TeleController(TeleService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @com.nabd.hms.shared.Idempotent
    @PutMapping("/{queueEntryId}/checks")
    @PreAuthorize("hasAuthority('clinical:edit')")
    ChecksResponse checks(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId,
                          @Valid @RequestBody ChecksRequest req, HttpServletRequest http) {
        return service.checks(tenantId, queueEntryId, staffId, canApprove(jwt), req, RequestMeta.clientIp(http));
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/{queueEntryId}/room")
    @PreAuthorize("hasAuthority('clinical:edit')")
    RoomResponse room(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId, HttpServletRequest http) {
        return service.room(tenantId, queueEntryId, staffId, canApprove(jwt), RequestMeta.clientIp(http));
    }

    @PostMapping("/{queueEntryId}/link")
    @PreAuthorize("hasAuthority('clinical:edit')")
    LinkResponse link(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId, HttpServletRequest http) {
        return service.link(tenantId, queueEntryId, staffId, canApprove(jwt), RequestMeta.clientIp(http));
    }

    @PostMapping("/{queueEntryId}/end")
    @PreAuthorize("hasAuthority('clinical:edit')")
    SessionView end(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId, HttpServletRequest http) {
        return service.end(tenantId, queueEntryId, staffId, canApprove(jwt), RequestMeta.clientIp(http));
    }

    @org.springframework.transaction.annotation.Transactional // caller lookup, gate and read share one pool connection
    @com.nabd.hms.shared.phiread.PhiRead("teleconsult_sessions")
    @GetMapping("/{queueEntryId}")
    @PreAuthorize("hasAuthority('clinical:view')")
    SessionView get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        return service.get(scope.tenantId(), queueEntryId);
    }

    private static boolean canApprove(Jwt jwt) {
        List<String> permissions = jwt.getClaimAsStringList("permissions");
        return permissions != null && permissions.contains(PrescriptionService.PERMISSION_CLINICAL_APPROVE);
    }
}

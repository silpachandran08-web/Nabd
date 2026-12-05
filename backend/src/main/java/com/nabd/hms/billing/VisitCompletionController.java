package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.VisitCompletion;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.common.RequestMeta;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** CLN-010: the solo doctor finishes the visit, takes payment and shares the Rx from the phone, in one idempotent call. */
@RestController
@RequestMapping("/v1/visits")
class VisitCompletionController {

    private final VisitCompletionService service;

    VisitCompletionController(VisitCompletionService service) {
        this.service = service;
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/{queueEntryId}/complete")
    @PreAuthorize("hasAuthority('clinical:edit') and hasAuthority('billing:create')")
    VisitCompletion.Response complete(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt,
                                      @PathVariable UUID queueEntryId, @Valid @RequestBody VisitCompletion.Request req, HttpServletRequest http) {
        return service.complete(jwt, tenantId, staffId, RequestMeta.clientIp(http), queueEntryId, req);
    }
}

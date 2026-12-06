package com.nabd.hms.engagement;

import com.nabd.hms.common.TenantContext;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/** COM-057: NPS per doctor and per clinic. Aggregates only. A caller without reports:export (a doctor) sees only their own answers. */
@RestController
public class OwnerFeedbackController {

    private final FeedbackService service;
    private final TenantContext tenant;

    OwnerFeedbackController(FeedbackService service, TenantContext tenant) {
        this.service = service;
        this.tenant = tenant;
    }

    @GetMapping("/v1/owner/feedback/nps")
    @PreAuthorize("hasAuthority('reports:view')")
    @Transactional(readOnly = true)
    public FeedbackService.Nps nps(Authentication auth, @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                   @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                   @RequestParam(defaultValue = "doctor") String groupBy) {
        boolean wide = auth.getAuthorities().stream().anyMatch(a -> "reports:export".equals(a.getAuthority()));
        UUID own = wide || !(auth.getPrincipal() instanceof Jwt jwt) ? null : UUID.fromString(jwt.getSubject());
        return service.nps(tenant.current(), from, to, !"facility".equals(groupBy), own);
    }
}

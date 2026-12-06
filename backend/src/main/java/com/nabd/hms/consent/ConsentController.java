package com.nabd.hms.consent;

import com.nabd.hms.consent.internal.ConsentStore;
import com.nabd.hms.consent.internal.FhirConsentMapper;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * IDC-040: read APIs of the consent artefact. A staff session of a facility that is a party (requesting or providing) sees an artefact;
 * every other facility gets 404 (the row policy of the consent plane, not this class, decides). Reading needs clinical:view (the doctor
 * who approves) or compliance:view (the owner, who is the privacy officer of the clinic: no privacy:* permission exists). The request,
 * approval and revocation endpoints are IDC-041..052; the service they call is {@link com.nabd.hms.consent.api.ConsentArtefacts}.
 */
@RestController
class ConsentController {

    @Schema(name = "ConsentApprovalTag")
    record ApprovalTag(String capacity, String channel, Instant decidedAt) {
    }

    @Schema(name = "ConsentArtefactView")
    record ArtefactView(UUID id, String publicRef, String status, List<String> categories, Instant validUntil, List<ApprovalTag> approvals, int accessCount, Integer maxAccessCount) {
    }

    @Schema(name = "ConsentSummary")
    record Summary(UUID id, String publicRef, String status, List<String> categories, Instant validUntil, Instant createdAt, String role) {
    }

    @Schema(name = "ConsentSummaryPage")
    record SummaryPage(List<Summary> items, String nextCursor) {
    }

    private final ConsentArtefactService service;

    ConsentController(ConsentArtefactService service) {
        this.service = service;
    }

    @GetMapping("/v1/exchange/consents/{id}")
    @PreAuthorize("hasAnyAuthority('clinical:view', 'compliance:view')")
    ArtefactView get(@PathVariable UUID id) {
        ConsentArtefactService.Detail d = service.get(id);
        ConsentStore.Row r = d.row();
        List<ApprovalTag> tags = d.approvals().stream().filter(a -> "APPROVED".equals(a.decision())).map(a -> new ApprovalTag(a.capacity(), a.channel(), a.decidedAt())).toList();
        return new ArtefactView(r.id(), r.publicRef(), r.status(), r.categories(), r.validUntil(), tags, r.accessCount(), r.maxAccessCount());
    }

    @GetMapping("/v1/exchange/consents")
    @PreAuthorize("hasAnyAuthority('clinical:view', 'compliance:view')")
    SummaryPage list(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) String role, @RequestParam(required = false) String status,
                     @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit) {
        ConsentArtefactService.Listed l = service.list(UUID.fromString(jwt.getSubject()), role, status, cursor, limit);
        List<Summary> items = l.items().stream().map(r -> new Summary(r.id(), r.publicRef(), r.status(), r.categories(), r.validUntil(), r.createdAt(),
                r.requestingTenantId().equals(l.tenant()) ? "requester" : "provider")).toList();
        return new SummaryPage(items, l.nextCursor());
    }

    @GetMapping(value = "/v1/exchange/fhir/Consent/{id}", produces = "application/fhir+json")
    @PreAuthorize("hasAnyAuthority('clinical:view', 'compliance:view')")
    Map<String, Object> fhir(@PathVariable UUID id) {
        ConsentArtefactService.Detail d = service.get(id);
        return FhirConsentMapper.toFhir(d.row(), d.approvals());
    }
}

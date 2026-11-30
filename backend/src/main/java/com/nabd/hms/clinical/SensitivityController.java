package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.SensitivityMarkRequest;
import com.nabd.hms.clinical.dto.SensitivityResponse;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.iam.api.ActorDirectory;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** IDC-028: the author (or the patient's care team) marks or unmarks a clinical row sensitive. Idempotent; a change is audited. */
@RestController
@RequestMapping("/v1/clinical")
public class SensitivityController {

    private final SensitivityLabeler labeler;
    private final ClinicalReadScope scopes;
    private final AuditService audit;
    private final ActorDirectory actors;

    SensitivityController(SensitivityLabeler labeler, ClinicalReadScope scopes, AuditService audit, ActorDirectory actors) {
        this.labeler = labeler;
        this.scopes = scopes;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional
    @PostMapping("/{resourceType}/{id}/sensitivity")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public SensitivityResponse mark(@AuthenticationPrincipal Jwt jwt, @PathVariable String resourceType, @PathVariable UUID id,
                                    @Valid @RequestBody SensitivityMarkRequest req) {
        SensitivityLabeler.Resource r = SensitivityLabeler.Resource.of(resourceType).orElseThrow(ApiException::notFound);
        Set<String> requested = SensitivityLabeler.validCategories(req.categories());
        ReadScope scope = scopes.resolve(jwt);
        SensitivityLabeler.Facts f = labeler.facts(scope.tenantId(), r, id).orElseThrow(ApiException::notFound);
        scopes.requirePatient(scope, f.patientId()); // IDC-027 PDP: a patient the caller may not read stays a 404
        if (!scope.staffId().equals(f.authorId()) && !scopes.treatedBy(scope, f.patientId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "not-author", "Not the author",
                    "Only the record's author or the patient's care team can mark it sensitive.");
        }
        Set<String> after = labeler.mark(scope.tenantId(), r, id, f, requested);
        if (!after.equals(f.current())) {
            ActorDirectory.Actor actor = actors.findActor(scope.tenantId(), scope.staffId()).orElseThrow(ApiException::notFound);
            Map<String, Object> to = new LinkedHashMap<>();
            to.put("sensitivity", List.copyOf(after));
            to.put("reason", req.reason().trim());
            audit.record(scope.tenantId(), "staff", scope.staffId(), actor.name(), actor.role(), null,
                    "clinical_record.sensitivity_marked", r.table, id, Map.of("sensitivity", List.copyOf(f.current())), to);
        }
        return new SensitivityResponse(List.copyOf(after));
    }
}

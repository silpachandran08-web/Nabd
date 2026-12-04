package com.nabd.hms.clinical;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.clinical.dto.NoteAmendmentRequest;
import com.nabd.hms.clinical.dto.NoteAmendmentResponse;
import com.nabd.hms.clinical.dto.NoteResponse;
import com.nabd.hms.clinical.dto.NoteUpsertRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/v1/clinical/notes")
public class NoteController {

    private final NoteService service;
    private final ClinicalReadScope scopes;

    NoteController(NoteService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @org.springframework.transaction.annotation.Transactional // IDC-001: caller lookup, gate and read share one pool connection
    @com.nabd.hms.shared.phiread.PhiRead("note")
    @GetMapping("/{queueEntryId}")
    @PreAuthorize("hasAuthority('clinical:view')")
    public NoteResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireNote(scope, queueEntryId);
        return FieldGrantMasker.note(scope, service.get(scope.tenantId(), queueEntryId));
    }

    @com.nabd.hms.shared.Idempotent // CLN-009: a retried autosave after a dropped connection runs once (PATCH: only when the caller sends a UUID key)
    @PatchMapping("/{queueEntryId}")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public NoteResponse upsert(@CurrentTenant UUID tenantId, @PathVariable UUID queueEntryId,
                                @Valid @RequestBody NoteUpsertRequest req) {
        return service.upsert(tenantId, queueEntryId, req);
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/{queueEntryId}/sign")
    @PreAuthorize("hasAuthority('clinical:edit')")
    public NoteResponse sign(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        return service.sign(tenantId, queueEntryId, staffId, canApprove(jwt));
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/{queueEntryId}/amendments")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('clinical:edit')")
    public NoteAmendmentResponse amend(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId,
                                        @Valid @RequestBody NoteAmendmentRequest req) {
        return service.amend(tenantId, staffId, canApprove(jwt), queueEntryId, req);
    }

    @org.springframework.transaction.annotation.Transactional // IDC-001: caller lookup, gate and read share one pool connection
    @com.nabd.hms.shared.phiread.PhiRead("note_amendments")
    @GetMapping("/{queueEntryId}/amendments")
    @PreAuthorize("hasAuthority('clinical:view')")
    public List<NoteAmendmentResponse> listAmendments(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireNote(scope, queueEntryId);
        return FieldGrantMasker.amendments(scope, service.listAmendments(scope.tenantId(), queueEntryId));
    }

    private static boolean canApprove(Jwt jwt) {
        List<String> permissions = jwt.getClaimAsStringList("permissions");
        return permissions != null && permissions.contains(PrescriptionService.PERMISSION_CLINICAL_APPROVE);
    }
}

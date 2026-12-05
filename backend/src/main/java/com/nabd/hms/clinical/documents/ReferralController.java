package com.nabd.hms.clinical.documents;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.FieldGrantMasker;
import com.nabd.hms.clinical.PrescriptionService;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.common.RequestMeta;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

import static com.nabd.hms.clinical.documents.ReferralModels.PendingReferral;
import static com.nabd.hms.clinical.documents.ReferralModels.ReferralIn;
import static com.nabd.hms.clinical.documents.ReferralModels.ReferralRequest;
import static com.nabd.hms.clinical.documents.ReferralModels.ReferralResponse;

/** CLN-013: refer a patient to another department. Creating needs the same authority as issuing a document (clinical:edit or clinical:approve, visit doctor, licence). */
@RestController
@RequestMapping("/v1/clinical")
public class ReferralController {

    private final ReferralService service;
    private final ClinicalReadScope scopes;

    ReferralController(ReferralService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/visits/{queueEntryId}/referrals")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyAuthority('clinical:edit', 'clinical:approve')")
    public ReferralResponse create(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt,
                                   @PathVariable UUID queueEntryId, @Valid @RequestBody ReferralRequest req, HttpServletRequest http) {
        List<String> permissions = jwt.getClaimAsStringList("permissions");
        boolean canApprove = permissions != null && permissions.contains(PrescriptionService.PERMISSION_CLINICAL_APPROVE);
        return service.create(tenantId, staffId, canApprove, RequestMeta.clientIp(http), queueEntryId, req);
    }

    /** 204 when this visit did not come from a referral. */
    @org.springframework.transaction.annotation.Transactional // IDC-001: caller lookup, gate and read share one pool connection
    @com.nabd.hms.shared.phiread.PhiRead("visit_referral")
    @GetMapping("/visits/{queueEntryId}/referral-in")
    @PreAuthorize("hasAuthority('clinical:view')")
    public ResponseEntity<ReferralIn> incoming(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        return service.incoming(scope.tenantId(), queueEntryId)
                .map(r -> ResponseEntity.ok(new ReferralIn(r.referralId(), r.fromQueueEntryId(), r.reason(), r.urgency(), masked(scope, r.document()))))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    /** The desk's worklist of 'later' referrals still to book (reception holds queue:create). */
    @org.springframework.transaction.annotation.Transactional // IDC-001: the per-patient gate sets the tenant inside this transaction
    @com.nabd.hms.shared.phiread.PhiRead("referral_pending_list")
    @GetMapping("/referrals/pending")
    @PreAuthorize("hasAuthority('queue:create')")
    public List<PendingReferral> pending(@AuthenticationPrincipal Jwt jwt) {
        ReadScope scope = scopes.resolve(jwt);
        return scopes.permitted(scope, service.pendingLater(scope.tenantId()), PendingReferral::patientId); // IDC-001: only patients this caller may read
    }

    private static ClinicalDocumentModels.DocumentResponse masked(ReadScope scope, ClinicalDocumentModels.DocumentResponse d) {
        return new ClinicalDocumentModels.DocumentResponse(d.id(), d.patientId(), d.queueEntryId(), d.doctorId(), d.type(), d.status(),
                FieldGrantMasker.body(scope, d.body()), d.header(), d.issuedBy(), d.issuedAt(), d.createdAt(), d.updatedAt());
    }
}

package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.ResultsInboxDtos;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** CLN-015: the doctor's results inbox. A doctor sees their own results; a holder of clinical:approve sees the clinic's. */
@RestController
class ResultsInboxController {

    private final ResultsInboxService service;
    private final ClinicalReadScope scopes;

    ResultsInboxController(ResultsInboxService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    private static boolean canApprove(Jwt jwt) {
        List<String> permissions = jwt.getClaimAsStringList("permissions");
        return permissions != null && permissions.contains(PrescriptionService.PERMISSION_CLINICAL_APPROVE);
    }

    /** filter = new (default) | critical | all. Critical results still to acknowledge come first, oldest first; the rest newest first. */
    @Transactional // the per-patient policy check and the read share one connection
    @PhiRead("results_inbox_list")
    @GetMapping("/v1/clinical/results-inbox")
    @PreAuthorize("hasAuthority('clinical:view')")
    ResultsInboxDtos.Page list(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) String filter, @RequestParam(required = false) String cursor,
                               @RequestParam(defaultValue = "25") int limit) {
        ReadScope scope = scopes.resolve(jwt);
        ResultsInboxDtos.Page page = service.list(scope, canApprove(jwt), filter, cursor, limit);
        List<ResultsInboxDtos.Item> permitted = scopes.permitted(scope, page.items(), ResultsInboxDtos.Item::patientId); // only patients this caller may read
        return new ResultsInboxDtos.Page(permitted, page.nextCursor(), page.newCount(), page.criticalCount());
    }

    @Transactional
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/v1/clinical/results-inbox/{id}/acknowledge")
    @PreAuthorize("hasAuthority('clinical:edit')")
    ResultsInboxDtos.AcknowledgeResponse acknowledge(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                                     @Valid @RequestBody ResultsInboxDtos.AcknowledgeRequest req, HttpServletRequest http) {
        return service.acknowledge(UUID.fromString(jwt.getSubject()), canApprove(jwt), RequestMeta.clientIp(http), id, req);
    }

    @Transactional
    @com.nabd.hms.shared.Idempotent
    @PostMapping("/v1/clinical/results-inbox/{id}/message")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('clinical:edit')")
    ResultsInboxDtos.MessageResponse message(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                             @Valid @RequestBody ResultsInboxDtos.MessageRequest req, HttpServletRequest http) {
        return service.message(UUID.fromString(jwt.getSubject()), canApprove(jwt), RequestMeta.clientIp(http), id, req);
    }
}

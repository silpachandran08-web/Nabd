package com.nabd.hms.exchange.abdm;

import com.nabd.hms.shared.phiread.PhiRead;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * IDC-058: the release review of ABDM health-information requests (the approvals inbox, "ABDM" badge and SLA timer). The treating doctor (a clinician)
 * reviews; the privacy officer (compliance:approve) only once the request escalated. Release and deny are single-use: the request moves out of its
 * review state in the same transaction, so a second call is 409 and never releases twice. A release only starts the push; every consent check is
 * made again at the push.
 */
@RestController
class AbdmReviewController {

    @Schema(name = "Idc058HiRequest")
    record HiRequestView(UUID id, UUID patientId, String consentRef, List<String> hiTypes, Instant dataFrom, Instant dataTo, String status, Instant reviewDueAt,
                         Instant escalatedAt, Instant decidedAt, Instant pushedAt, String failureCode, Instant createdAt) {
    }

    private final AbdmHipService service;

    AbdmReviewController(AbdmHipService service) {
        this.service = service;
    }

    @GetMapping("/v1/exchange/abdm/hi-requests")
    @PreAuthorize("hasAnyAuthority('clinical:view', 'compliance:view')")
    @PhiRead(value = "abdm_hi_request_list", key = "patientId")
    List<HiRequestView> list(@AuthenticationPrincipal Jwt jwt, Authentication auth, @RequestParam(required = false) String status) {
        boolean seeAll = auth.getAuthorities().stream().anyMatch(a -> "compliance:view".equals(a.getAuthority()));
        return service.list(status, UUID.fromString(jwt.getSubject()), seeAll).stream().map(AbdmReviewController::view).toList();
    }

    @PostMapping("/v1/exchange/abdm/hi-requests/{id}/release")
    @PreAuthorize("hasAnyAuthority('clinical:edit', 'compliance:approve')")
    HiRequestView release(@AuthenticationPrincipal Jwt jwt, Authentication auth, @PathVariable UUID id) {
        AbdmHipService.Released r = service.release(id, UUID.fromString(jwt.getSubject()), officer(auth));
        service.startPush(r.tenant(), r.row().id()); // the review is done; the push (and its retries) run outside this request's transaction
        return view(service.get(r.row().id()));
    }

    @PostMapping("/v1/exchange/abdm/hi-requests/{id}/deny")
    @PreAuthorize("hasAnyAuthority('clinical:edit', 'compliance:approve')")
    HiRequestView deny(@AuthenticationPrincipal Jwt jwt, Authentication auth, @PathVariable UUID id) {
        return view(service.deny(id, UUID.fromString(jwt.getSubject()), officer(auth)));
    }

    private static boolean officer(Authentication auth) {
        return auth.getAuthorities().stream().anyMatch(a -> "compliance:approve".equals(a.getAuthority()));
    }

    private static HiRequestView view(HiRequests.Row r) {
        return new HiRequestView(r.id(), r.patientId(), r.consentRef(), r.hiTypes(), r.from(), r.to(), r.status(), r.reviewDueAt(), r.escalatedAt(), r.decidedAt(), r.pushedAt(),
                r.failureCode(), r.createdAt());
    }
}

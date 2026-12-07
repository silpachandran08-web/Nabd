package com.nabd.hms.insurance.web;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.insurance.internal.ClaimService;
import com.nabd.hms.insurance.web.ClaimDtos.ClaimDetail;
import com.nabd.hms.insurance.web.ClaimDtos.ClaimList;
import com.nabd.hms.insurance.web.ClaimDtos.ClaimRequest;
import com.nabd.hms.insurance.web.ClaimDtos.QueryReplyRequest;
import com.nabd.hms.insurance.web.ClaimDtos.Receivables;
import com.nabd.hms.insurance.web.ClaimDtos.RejectionRequest;
import com.nabd.hms.insurance.web.ClaimDtos.SettlementRequest;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/**
 * FIN-038: cashless claims (submit, track, settle). Behind the same `insurance` entitlement as the rest of /v1/insurance
 * (InsuranceEntitlementGuard). insurance:view reads, insurance:edit changes; the receivables report is reports:view.
 */
@RestController
@RequestMapping("/v1/insurance")
public class ClaimController {

    private final ClaimService service;

    ClaimController(ClaimService service) {
        this.service = service;
    }

    /**
     * Creates the claim for an invoice's payer share and sends it through the market's claims partner. 409 CLAIM_EXISTS, 422 PAYER_SHARE_ZERO /
     * CLAIM_ADAPTER_UNAVAILABLE / PAYER_IDENTIFIER_MISSING / PREAUTH_NOT_APPROVED / PREAUTH_UNVERIFIABLE / PREAUTH_PAYER_MISMATCH / DOCUMENT_UNKNOWN,
     * 503 CLAIM_PARTNER_UNAVAILABLE. A claim the partner refuses is stored as scrub_failed (201) and can be sent again.
     */
    @Idempotent
    @PostMapping("/claims")
    @PreAuthorize("hasAuthority('insurance:edit')")
    public ResponseEntity<ClaimDetail> submit(@CurrentStaff UUID staffId, @Valid @RequestBody ClaimRequest req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.submit(staffId, RequestMeta.clientIp(http), req));
    }

    /** The claims board: newest first, filtered by status and payer, paged by cursor. */
    @PhiRead("insurance_claim_list")
    @GetMapping("/claims")
    @PreAuthorize("hasAuthority('insurance:view')")
    public ClaimList list(@RequestParam(required = false) String status, @RequestParam(required = false) UUID payerId,
                          @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit) {
        return service.list(status, payerId, cursor, limit);
    }

    @PhiRead("insurance_claim")
    @GetMapping("/claims/{claimId}")
    @PreAuthorize("hasAuthority('insurance:view')")
    public ClaimDetail get(@PathVariable UUID claimId) {
        return service.get(claimId);
    }

    /**
     * The insurer's remittance: the paid part is posted as an insurance payment on the invoice, deductions wait for a decision. The same
     * settlementRef again returns the claim with replayed = true and posts nothing. 409 SETTLEMENT_REF_CONFLICT / CLAIM_NOT_OPEN,
     * 422 SETTLEMENT_EXCEEDS_CLAIM / SETTLEMENT_EMPTY / PAYER_OVERPAYMENT.
     */
    @Idempotent
    @PostMapping("/claims/{claimId}/settlements")
    @PreAuthorize("hasAuthority('insurance:edit')")
    public ClaimDetail settle(@CurrentStaff UUID staffId, @PathVariable UUID claimId, @Valid @RequestBody SettlementRequest req, HttpServletRequest http) {
        return service.settle(staffId, RequestMeta.clientIp(http), claimId, req);
    }

    /** The insurer rejected the claim: what is unpaid goes to the decision queue with the reason. Idempotent per noticeRef. */
    @Idempotent
    @PostMapping("/claims/{claimId}/rejection")
    @PreAuthorize("hasAuthority('insurance:edit')")
    public ClaimDetail reject(@CurrentStaff UUID staffId, @PathVariable UUID claimId, @Valid @RequestBody RejectionRequest req, HttpServletRequest http) {
        return service.reject(staffId, RequestMeta.clientIp(http), claimId, req);
    }

    /** Asks the partner for the claim's latest status (under review, queried, approved). 409 CLAIM_NOT_OPEN, 503 CLAIM_PARTNER_UNAVAILABLE. */
    @Idempotent
    @PostMapping("/claims/{claimId}/sync")
    @PreAuthorize("hasAuthority('insurance:edit')")
    public ClaimDetail sync(@CurrentStaff UUID staffId, @PathVariable UUID claimId, HttpServletRequest http) {
        return service.sync(staffId, RequestMeta.clientIp(http), claimId);
    }

    /** Answers the insurer's query; the answer is kept on the claim's timeline. 409 CLAIM_NOT_QUERIED. */
    @Idempotent
    @PostMapping("/claims/{claimId}/query-reply")
    @PreAuthorize("hasAuthority('insurance:edit')")
    public ClaimDetail reply(@CurrentStaff UUID staffId, @PathVariable UUID claimId, @Valid @RequestBody QueryReplyRequest req, HttpServletRequest http) {
        return service.reply(staffId, RequestMeta.clientIp(http), claimId, req.message());
    }

    /** What each insurer still owes, by ageing bucket (days since submission); asOf is a clinic date, default today. */
    @GetMapping("/receivables")
    @PreAuthorize("hasAuthority('reports:view')")
    public Receivables receivables(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return service.receivables(asOf);
    }
}

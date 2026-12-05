package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.Referrals;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/** FIN-034: referral sources for the desk picker, the owner's revenue-by-referrer report and the market-flagged referral-fee rules. */
@RestController
class ReferralSourceController {

    private final ReferralSourceService service;

    ReferralSourceController(ReferralSourceService service) {
        this.service = service;
    }

    /** The active referral sources of the clinic, for the one-tap picker at registration. */
    @GetMapping("/v1/referral-sources")
    @PreAuthorize("hasAuthority('queue:view')")
    Referrals.SourceList sources() {
        return service.sources();
    }

    @Idempotent
    @PostMapping("/v1/referral-sources")
    @PreAuthorize("hasAuthority('queue:create')")
    ResponseEntity<Referrals.Source> create(@CurrentStaff UUID staffId, @Valid @RequestBody Referrals.SourceRequest req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.createSource(staffId, RequestMeta.clientIp(http), req));
    }

    /** Owner only. feeMinor appears only where the market's referral-fee flag is on. */
    @GetMapping("/v1/payouts/referrals/report")
    @PreAuthorize("hasAuthority('reports:view')")
    Referrals.Report report(@CurrentStaff UUID staffId, @RequestParam LocalDate from, @RequestParam LocalDate to) {
        return service.report(staffId, from, to);
    }

    /** 403 FEATURE_DISABLED_BY_COMPLIANCE unless the market flag is on. */
    @GetMapping("/v1/payouts/referral-fee-rules")
    @PreAuthorize("hasAuthority('payouts:view')")
    Referrals.FeeRuleList feeRules(@CurrentStaff UUID staffId) {
        return service.feeRules(staffId);
    }

    /** Owner only; 403 FEATURE_DISABLED_BY_COMPLIANCE unless the market flag is on. */
    @Idempotent
    @PutMapping("/v1/payouts/referral-fee-rules/{referrerId}")
    @PreAuthorize("hasAuthority('payouts:manage')")
    Referrals.FeeRule setFeeRule(@CurrentStaff UUID staffId, @PathVariable UUID referrerId, @Valid @RequestBody Referrals.FeeRuleRequest req, HttpServletRequest http) {
        return service.setFeeRule(staffId, RequestMeta.clientIp(http), referrerId, req);
    }
}

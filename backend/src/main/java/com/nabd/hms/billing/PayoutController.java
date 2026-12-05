package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.Payouts;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** FIN-033: revenue-share rules, monthly payout statements, approval (owner, step-up) and export. */
@RestController
@RequestMapping("/v1/payouts")
class PayoutController {

    private final PayoutService service;

    private final ReferralSourceService referrals;

    PayoutController(PayoutService service, ReferralSourceService referrals) {
        this.service = service;
        this.referrals = referrals;
    }

    @GetMapping("/rules/{doctorId}")
    @PreAuthorize("hasAuthority('payouts:view')")
    Payouts.RulesResponse rules(@PathVariable UUID doctorId) {
        return service.rules(doctorId);
    }

    /** Replaces the doctor's rules. Owner only. 422 OVERLAPPING_RULES. */
    @Idempotent
    @PutMapping("/rules/{doctorId}")
    @PreAuthorize("hasAuthority('payouts:manage')")
    Payouts.RulesResponse setRules(@CurrentStaff UUID staffId, @PathVariable UUID doctorId, @Valid @RequestBody Payouts.RulesRequest req, HttpServletRequest http) {
        return service.setRules(staffId, RequestMeta.clientIp(http), doctorId, req.rules());
    }

    /** Builds (or rebuilds) the draft statements of the month for every doctor with rules; approved ones are left as they are. */
    @Idempotent
    @PostMapping("/statements/generate")
    @PreAuthorize("hasAuthority('payouts:manage')")
    List<Payouts.Statement> generate(@Valid @RequestBody Payouts.GenerateRequest req) {
        return service.generate(req.month());
    }

    @GetMapping("/statements")
    @PreAuthorize("hasAuthority('payouts:view')")
    Payouts.ListResponse list(@RequestParam(required = false) String month, @RequestParam(required = false) UUID doctorId, @RequestParam(required = false) String cursor) {
        return service.list(month, doctorId, cursor);
    }

    @GetMapping("/statements/{id}")
    @PreAuthorize("hasAuthority('payouts:view')")
    Payouts.Detail get(@PathVariable UUID id) {
        Payouts.Detail d = service.detail(id);
        // FIN-034: the referral-fee section exists only where the market flag is on
        return new Payouts.Detail(d.statement(), d.lines(), d.adjustments(), referrals.statementFees(d.statement()));
    }

    /** Owner only, with a step-up token whose target is "payout:approve:{id}". 403 STEP_UP_REQUIRED, 409 ALREADY_APPROVED. */
    @Idempotent
    @PostMapping("/statements/{id}/approve")
    @PreAuthorize("hasAuthority('payouts:approve')")
    Payouts.Detail approve(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody(required = false) Payouts.ApproveRequest req,
                           @RequestHeader(value = "X-Step-Up-Token", required = false) String stepUpToken, HttpServletRequest http) {
        return service.approve(staffId, RequestMeta.clientIp(http), id, req == null ? null : req.adjustments(), stepUpToken);
    }

    /** format = csv | pdf; approved statements only (409 NOT_APPROVED). */
    @GetMapping("/statements/{id}/export")
    @PreAuthorize("hasAuthority('payouts:view')")
    ResponseEntity<byte[]> export(@CurrentStaff UUID staffId, @PathVariable UUID id, @RequestParam(defaultValue = "csv") String format, HttpServletRequest http) {
        PayoutService.Export e = service.export(staffId, RequestMeta.clientIp(http), id, format);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(e.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(e.filename()).build().toString()).body(e.body());
    }
}

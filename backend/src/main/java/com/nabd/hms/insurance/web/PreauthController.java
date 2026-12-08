package com.nabd.hms.insurance.web;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.insurance.internal.PreauthService;
import com.nabd.hms.insurance.web.PreauthDtos.Created;
import com.nabd.hms.insurance.web.PreauthDtos.EnhancementCreated;
import com.nabd.hms.insurance.web.PreauthDtos.EnhancementRequest;
import com.nabd.hms.insurance.web.PreauthDtos.PackageCheck;
import com.nabd.hms.insurance.web.PreauthDtos.PackageCheckRequest;
import com.nabd.hms.insurance.web.PreauthDtos.PackageItem;
import com.nabd.hms.insurance.web.PreauthDtos.PackageList;
import com.nabd.hms.insurance.web.PreauthDtos.PackageRequest;
import com.nabd.hms.insurance.web.PreauthDtos.PreauthDetail;
import com.nabd.hms.insurance.web.PreauthDtos.PreauthList;
import com.nabd.hms.insurance.web.PreauthDtos.PreauthRequest;
import com.nabd.hms.insurance.web.PreauthDtos.QueryResponseRequest;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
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

import java.util.UUID;

/**
 * FIN-037: cashless pre-authorisation and enhancement. Behind the clinic's `insurance` entitlement like every /v1/insurance path.
 * insurance:view reads, insurance:edit changes. The partner is called by a worker, never from these requests.
 */
@RestController
@RequestMapping("/v1/insurance")
public class PreauthController {

    private final PreauthService service;

    PreauthController(PreauthService service) {
        this.service = service;
    }

    /** Queues the pre-auth for the partner (status draft; the worker moves it to submitted within seconds). 409 OPEN_PREAUTH_EXISTS / PREAUTH_NOT_AVAILABLE; 422 MISSING_REQUIRED_DOCS and the policy errors. */
    @Idempotent
    @PostMapping("/preauths")
    @PreAuthorize("hasAuthority('insurance:edit')")
    public ResponseEntity<Created> create(@CurrentStaff UUID staffId, @Valid @RequestBody PreauthRequest req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(staffId, RequestMeta.clientIp(http), req));
    }

    /** Pre-auths of the clinic, newest first (at most 100); status, patientId and visitId narrow the list. */
    @PhiRead("insurance_preauth_list")
    @GetMapping("/preauths")
    @PreAuthorize("hasAuthority('insurance:view')")
    public PreauthList list(@RequestParam(required = false) String status, @RequestParam(required = false) UUID patientId, @RequestParam(required = false) UUID visitId) {
        return service.list(status, patientId, visitId);
    }

    /** One pre-auth with its enhancements, event timeline, cumulative approved amount and the patient share estimate. */
    @PhiRead("insurance_preauth")
    @GetMapping("/preauths/{id}")
    @PreAuthorize("hasAuthority('insurance:view')")
    public PreauthDetail detail(@PathVariable UUID id) {
        return service.detail(id);
    }

    /** 409 PREAUTH_NOT_APPROVED / OPEN_PREAUTH_EXISTS. */
    @Idempotent
    @PostMapping("/preauths/{id}/enhancements")
    @PreAuthorize("hasAuthority('insurance:edit')")
    public ResponseEntity<EnhancementCreated> enhance(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody EnhancementRequest req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.enhance(staffId, RequestMeta.clientIp(http), id, req));
    }

    /** Answers the insurer's open question; queued for the partner. 409 NO_OPEN_QUERY. */
    @Idempotent
    @PostMapping("/preauths/{id}/query-responses")
    @PreAuthorize("hasAuthority('insurance:edit')")
    public ResponseEntity<Void> answerQuery(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody QueryResponseRequest req, HttpServletRequest http) {
        service.answerQuery(staffId, RequestMeta.clientIp(http), id, req);
        return ResponseEntity.accepted().build();
    }

    /** Withdraws a request the partner never received. 409 PREAUTH_NOT_CANCELLABLE. */
    @PostMapping("/preauths/{id}/cancel")
    @PreAuthorize("hasAuthority('insurance:edit')")
    public ResponseEntity<Void> cancel(@CurrentStaff UUID staffId, @PathVariable UUID id, HttpServletRequest http) {
        service.cancel(staffId, RequestMeta.clientIp(http), id);
        return ResponseEntity.noContent().build();
    }

    /** Before submitting: for a government-scheme payer, which procedures are outside the payer's package list. Changes nothing. */
    @PostMapping("/preauths/package-check")
    @PreAuthorize("hasAuthority('insurance:view')")
    public PackageCheck packageCheck(@Valid @RequestBody PackageCheckRequest req) {
        return service.check(req);
    }

    @GetMapping("/payers/{payerId}/packages")
    @PreAuthorize("hasAuthority('insurance:view')")
    public PackageList packages(@PathVariable UUID payerId) {
        return service.packages(payerId);
    }

    /** One package (code, name, rate in major units) of a government-scheme payer, from the scheme's own list. 409 DUPLICATE_PACKAGE. */
    @Idempotent
    @PostMapping("/payers/{payerId}/packages")
    @PreAuthorize("hasAuthority('insurance:edit')")
    public ResponseEntity<PackageItem> addPackage(@CurrentStaff UUID staffId, @PathVariable UUID payerId, @Valid @RequestBody PackageRequest req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.addPackage(staffId, RequestMeta.clientIp(http), payerId, req));
    }
}

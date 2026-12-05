package com.nabd.hms.lab;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.lab.LabSendOutDtos.Created;
import com.nabd.hms.lab.LabSendOutDtos.Partner;
import com.nabd.hms.lab.LabSendOutDtos.PartnerRequest;
import com.nabd.hms.lab.LabSendOutDtos.ResultsRequest;
import com.nabd.hms.lab.LabSendOutDtos.SendOut;
import com.nabd.hms.lab.LabSendOutDtos.SendOutRequest;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** PHL-055: partner labs and send-out manifests. Behind the `lab` entitlement (LabEntitlementGuard). */
@RestController
public class LabSendOutController {

    private final LabSendOutService service;

    LabSendOutController(LabSendOutService service) {
        this.service = service;
    }

    /** Add a partner lab. 409 name taken. */
    @Idempotent
    @PostMapping("/v1/lab/partner-labs")
    @PreAuthorize("hasAuthority('lab:catalogue')")
    public ResponseEntity<Partner> createPartner(@CurrentStaff UUID staffId, @Valid @RequestBody PartnerRequest req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.createPartner(staffId, RequestMeta.clientIp(http), req));
    }

    @GetMapping("/v1/lab/partner-labs")
    @PreAuthorize("hasAuthority('lab:view')")
    public List<Partner> partners() {
        return service.partners();
    }

    /** Create and dispatch a manifest; its samples become in_transit. 404 partner or sample, 409 sample not just collected or test already sent out. */
    @Idempotent
    @PostMapping("/v1/lab/send-outs")
    @PreAuthorize("hasAuthority('lab:collect')")
    public ResponseEntity<Created> create(@CurrentStaff UUID staffId, @Valid @RequestBody SendOutRequest req, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.dispatch(staffId, RequestMeta.clientIp(http), req));
    }

    /** Send-outs newest first; open=true hides completed ones, overdue=true keeps only those past the partner's TAT. */
    @GetMapping("/v1/lab/send-outs")
    @PreAuthorize("hasAuthority('lab:view')")
    public List<SendOut> list(@RequestParam(defaultValue = "false") boolean open, @RequestParam(defaultValue = "false") boolean overdue) {
        return service.list(open, overdue);
    }

    /** One manifest with its lines (the printout). 404. */
    @GetMapping("/v1/lab/send-outs/{id}")
    @PreAuthorize("hasAuthority('lab:view')")
    public SendOut get(@PathVariable UUID id) {
        return service.get(id);
    }

    /** Attach the partner's results. 404, 400 a test not on this send-out. */
    @Idempotent
    @PostMapping("/v1/lab/send-outs/{id}/results")
    @PreAuthorize("hasAuthority('lab:result')")
    public SendOut results(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody ResultsRequest req, HttpServletRequest http) {
        return service.attachResults(id, staffId, RequestMeta.clientIp(http), req);
    }
}

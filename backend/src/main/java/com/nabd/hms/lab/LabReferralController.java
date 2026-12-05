package com.nabd.hms.lab;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.lab.LabReferralDtos.ReferralReport;
import com.nabd.hms.lab.LabReferralDtos.Sharing;
import com.nabd.hms.lab.LabReferralDtos.SharingRequest;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/** PHL-058: referrals by doctor and the per-doctor report sharing. Both are the lab owner's (lab:export), behind the `lab` entitlement. */
@RestController
public class LabReferralController {

    private final LabReferralService service;

    LabReferralController(LabReferralService service) {
        this.service = service;
    }

    /** Orders, tests and list-price revenue per referring doctor for from..to (clinic days, both included; default this month). 400 for a period over a year. */
    @GetMapping("/v1/reports/lab/referrals")
    @PreAuthorize("hasAuthority('lab:export')")
    public ReferralReport referrals(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return service.report(from, to);
    }

    /** Switches report sharing on or off for a referring doctor and sets where the link goes. 404 unknown doctor, 422 on with no contact. */
    @Idempotent
    @PutMapping("/v1/lab/referring-doctors/{id}/sharing")
    @PreAuthorize("hasAuthority('lab:export')")
    public Sharing sharing(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody SharingRequest req, HttpServletRequest http) {
        return service.setSharing(staffId, RequestMeta.clientIp(http), id, req);
    }
}

package com.nabd.hms.reports;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.reports.dto.OwnerBranchSummaryResponse;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/** PLT-025: GET /v1/owner/branches/summary?date=YYYY-MM-DD&range=today|d7|d30. reports:view plus the Owner role (checked in the service). */
@RestController
@RequestMapping("/v1/owner/branches/summary")
public class OwnerBranchSummaryController {

    private final OwnerBranchSummaryService service;

    OwnerBranchSummaryController(OwnerBranchSummaryService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('reports:view')")
    public OwnerBranchSummaryResponse summary(@CurrentTenant UUID tenantId, @CurrentStaff UUID staffId,
                                              @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                              @RequestParam(required = false) String range) {
        return service.summary(tenantId, staffId, date, range);
    }
}

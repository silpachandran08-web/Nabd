package com.nabd.hms.reports;

import com.nabd.hms.common.CurrentTenant;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * ADM-050: GET /v1/reports/tax-summary?month=2026-09[&taxRegistrationId]. Only answers when {@code month} is given, so the library's
 * tax-summary frame (ADM-047, GET /v1/reports/{reportId}) stays reachable. Own literal path, so it documents on its own in OpenAPI.
 */
@RestController
class TaxSummaryController {

    private final TaxSummaryService service;

    TaxSummaryController(TaxSummaryService service) {
        this.service = service;
    }

    @GetMapping(value = "/v1/reports/tax-summary", params = "month")
    @PreAuthorize("hasAuthority('reports:view')")
    TaxSummaryService.Summary summary(@CurrentTenant UUID tenantId, @RequestParam String month, @RequestParam(required = false) UUID taxRegistrationId) {
        return service.summary(tenantId, month, taxRegistrationId);
    }
}

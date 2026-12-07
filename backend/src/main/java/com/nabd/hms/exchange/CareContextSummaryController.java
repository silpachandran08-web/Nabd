package com.nabd.hms.exchange;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/** IDC-057: the owner's HIE-CM card (Integrations): how many visits are linked as ABDM care contexts, how many wait, are dead after 24 h of retries, or were skipped, and the last link. Counts only. */
@RestController
class CareContextSummaryController {

    @Schema(name = "Idc057CareContextSummary")
    record Response(long linked, long waiting, long dead, long skipped, Instant lastLinkedAt) {
    }

    private final CareContextService service;

    CareContextSummaryController(CareContextService service) {
        this.service = service;
    }

    @GetMapping("/v1/settings/integrations/abdm/care-contexts")
    @PreAuthorize("hasAuthority('setup:view')")
    Response get() {
        CareContextRepository.Summary s = service.summary();
        return new Response(s.linked(), s.pending(), s.dead(), s.skipped(), s.lastLinkedAt());
    }
}

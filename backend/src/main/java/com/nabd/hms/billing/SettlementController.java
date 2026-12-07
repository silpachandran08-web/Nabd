package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.Fin022Settlements;
import com.nabd.hms.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.nabd.hms.common.CurrentTenant;

import java.time.LocalDate;
import java.util.UUID;

/** FIN-022: reports:view and billing:approve together, i.e. the Owner (and Clinic Manager); a doctor has reports:view only, the receptionist billing:approve only. */
@RestController
@RequestMapping("/v1/billing/settlements")
public class SettlementController {

    private static final String GATE = "hasAuthority('reports:view') and hasAuthority('billing:approve')";

    private final SettlementService service;

    SettlementController(SettlementService service) {
        this.service = service;
    }

    /** status: matched (every line matched) or exceptions (at least one line is not). */
    @GetMapping
    @PreAuthorize(GATE)
    public Fin022Settlements.Page list(@CurrentTenant UUID tenantId,
                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                       @RequestParam(required = false) String status,
                                       @RequestParam(required = false) String cursor,
                                       @RequestParam(defaultValue = "50") int limit) {
        return service.list(tenantId, from, to, oneOf(status, "matched", "exceptions"), cursor, limit);
    }

    @GetMapping("/{id}/lines")
    @PreAuthorize(GATE)
    public Fin022Settlements.Lines lines(@CurrentTenant UUID tenantId, @PathVariable UUID id,
                                         @RequestParam(required = false) String status) {
        return service.lines(tenantId, id, oneOf(status, "matched", "mismatch", "unknown", "pending"));
    }

    /** The "unsettled" exception: a gateway payment recorded 3 or more days ago that no settlement lists. */
    @GetMapping("/unsettled")
    @PreAuthorize(GATE)
    public Fin022Settlements.UnsettledList unsettled(@CurrentTenant UUID tenantId, @RequestParam(defaultValue = "100") int limit) {
        return service.unsettled(tenantId, limit);
    }

    /** The status filter, lower-cased; anything outside the allowed set is a 400 (never a 500). */
    private static String oneOf(String status, String... allowed) {
        if (status == null || status.isBlank()) return null;
        String s = status.toLowerCase(java.util.Locale.ROOT);
        if (!java.util.List.of(allowed).contains(s)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "status must be one of " + String.join(", ", allowed) + ".");
        }
        return s;
    }
}

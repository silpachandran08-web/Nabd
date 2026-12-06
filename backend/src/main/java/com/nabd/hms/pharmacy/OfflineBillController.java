package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.pharmacy.dto.OfflineBillDtos;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** PHL-036: bills made offline sync exactly once. Safe to repeat: the client bill id is the key (no Idempotency-Key header needed). */
@RestController
public class OfflineBillController {

    private final OfflineBillSyncService service;

    OfflineBillController(OfflineBillSyncService service) {
        this.service = service;
    }

    @PostMapping("/v1/pharmacy/sync/bills")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:dispense') and hasAuthority('billing:create')")
    public OfflineBillDtos.Response sync(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody OfflineBillDtos.Request req, HttpServletRequest http) {
        List<String> permissions = jwt.getClaimAsStringList("permissions"); // taking money needs the grant of POST /invoices/{id}/payments
        boolean pays = req.bills().stream().anyMatch(b -> b.payments() != null && !b.payments().isEmpty());
        if (pays && (permissions == null || !permissions.contains("billing:edit"))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "payment-not-permitted", "Payment not permitted", "Your role cannot record payments.");
        }
        return service.sync(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req);
    }
}

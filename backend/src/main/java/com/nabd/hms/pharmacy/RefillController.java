package com.nabd.hms.pharmacy;

import com.nabd.hms.common.RequestMeta;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** PHL-031: the refill lane of the pharmacy worklist. */
@RestController
@RequestMapping("/v1/pharmacy")
public class RefillController {

    private final RefillService service;

    RefillController(RefillService service) {
        this.service = service;
    }

    @GetMapping("/refill-requests")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public List<RefillService.Request> list(@RequestParam(required = false) String status) {
        return service.list(status);
    }

    /** The desk records a patient's request (a call or a visit); the WhatsApp "Refill please" tap arrives with the bot flow. */
    @PostMapping("/refill-schedules/{id}/request")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public RefillService.Request request(@PathVariable UUID id) {
        return service.request(id);
    }

    @PostMapping("/refill-requests/{id}/approve")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public RefillService.Request approve(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, HttpServletRequest http) {
        return service.approve(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), id);
    }

    /** 409 approval-required for a restricted class until approved; asking again is harmless. */
    @PostMapping("/refill-requests/{id}/packed")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public RefillService.Request packed(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, HttpServletRequest http) {
        return service.packed(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), id);
    }
}

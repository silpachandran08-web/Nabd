package com.nabd.hms.pharmacy;

import com.nabd.hms.pharmacy.dto.OpenBalanceDtos;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PHL-015: balances waiting for a later visit. */
@RestController
@RequestMapping("/v1/pharmacy/open-balances")
public class OpenBalanceController {

    private final OpenBalanceService service;

    OpenBalanceController(OpenBalanceService service) {
        this.service = service;
    }

    /** Open prescriptions with something left to dispense, newest first; itemId keeps those holding that item (the GRN banner). */
    @GetMapping
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public OpenBalanceDtos.Page list(@RequestParam(required = false) UUID itemId, @RequestParam(required = false) String cursor,
                                     @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return service.list(itemId, cursor, limit);
    }

    /** Asks for a "ready for pickup" message per entry; the same entry is told once per fill, so a retry is harmless. */
    @PostMapping("/notify")
    @com.nabd.hms.organization.api.RequiresEntitlement("pharmacy_inhouse")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public OpenBalanceDtos.NotifyResult notify(@Valid @RequestBody OpenBalanceDtos.NotifyRequest req) {
        return service.notify(req.worklistEntryIds());
    }
}

package com.nabd.hms.pharmacy;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.pharmacy.dto.CustomerDtos;
import com.nabd.hms.pharmacy.dto.PrescriberDtos;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * PHL-033: the standalone pharmacy's light customer list and the directory of local prescribers, both for the POS.
 * Every call needs pharmacy:dispense. A clinic whose pharmacy is only an external partner (mode external) has no POS: 404.
 */
@RestController
@RequestMapping("/v1/pharmacy")
public class PharmacyCustomerController {

    private final PharmacyCustomerService service;

    PharmacyCustomerController(PharmacyCustomerService service) {
        this.service = service;
    }

    /** By phone digits (3 or more) or name letters (3 or more); anything shorter answers an empty list. Phones are masked. */
    @PhiRead(value = "pharmacy_customer_list")
    @GetMapping("/customers")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public List<CustomerDtos.Customer> customers(@RequestParam(required = false) String q) {
        return service.search(q);
    }

    /** 400 when the notice was not shown or the basis is not one of consent, contract, legal_obligation; 201 either way: created=false when the phone and name were already listed. */
    @Idempotent
    @PostMapping("/customers")
    @ResponseStatus(HttpStatus.CREATED)
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public CustomerDtos.Created createCustomer(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody CustomerDtos.CreateRequest req, HttpServletRequest http) {
        return service.create(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req);
    }

    /** The address a Schedule H1 register row needs; asked only when such an item is sold. */
    @PatchMapping("/customers/{id}/address")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public CustomerDtos.Customer setAddress(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody CustomerDtos.AddressRequest req,
                                            HttpServletRequest http) {
        return service.setAddress(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), id, req);
    }

    /** Local prescribers whose name or registration number starts with q (no q: the most recently seen), at most 30. */
    @GetMapping("/prescribers")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public List<PrescriberDtos.Entry> prescribers(@RequestParam(required = false) String q) {
        return service.prescribers(q);
    }

    @PatchMapping("/prescribers/{id}")
    @RequiresPharmacyMode(PharmacyMode.HYBRID)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public PrescriberDtos.Entry patchPrescriber(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody PrescriberDtos.PatchRequest req,
                                                HttpServletRequest http) {
        return service.patchPrescriber(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), id, req);
    }
}

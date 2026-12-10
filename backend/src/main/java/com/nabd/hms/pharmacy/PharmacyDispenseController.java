package com.nabd.hms.pharmacy;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.pharmacy.dto.DispenseDtos;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PHL-014: dispense an e-Rx into a bill in one action. */
@RestController
public class PharmacyDispenseController {

    private final PharmacyDispenseService service;

    private final com.nabd.hms.shared.phiread.PhiReadRecorder phiReads;

    PharmacyDispenseController(PharmacyDispenseService service, com.nabd.hms.shared.phiread.PhiReadRecorder phiReads) {
        this.service = service;
        this.phiReads = phiReads;
    }

    /** The pre-filled bill for a worklist entry (or its prescription): lines, mapped items, proposed quantities and FEFO batches. */
    @GetMapping("/v1/pharmacy/dispenses/proposal")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public DispenseDtos.Proposal proposal(@RequestParam(required = false) UUID worklistEntryId, @RequestParam(required = false) UUID prescriptionId) {
        return service.proposal(worklistEntryId, prescriptionId);
    }

    /** Idempotency-Key required: a retry after a timeout replays the first result (no second invoice or stock movement). */
    @Idempotent
    @PostMapping("/v1/pharmacy/dispenses")
    @com.nabd.hms.organization.api.RequiresEntitlement("pharmacy_inhouse")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    @ResponseStatus(HttpStatus.CREATED)
    public DispenseDtos.Created dispense(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody DispenseDtos.Request req, HttpServletRequest http) {
        return service.dispense(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req);
    }

    /** One action: the signed e-Rx becomes the bill as prescribed (see the service). Repeating it returns the first bill. */
    @Idempotent
    @PostMapping("/v1/pharmacy/dispenses/from-rx")
    @com.nabd.hms.organization.api.RequiresEntitlement("pharmacy_inhouse")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    @ResponseStatus(HttpStatus.CREATED)
    public DispenseDtos.FromRxResult fromRx(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody DispenseDtos.FromRxRequest req, HttpServletRequest http) {
        return service.fromRx(UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http), req);
    }

    /** PHL-016: stocked equivalents (same ingredients, strength, form; never a controlled class) of an item, or of the drug master product given. */
    @GetMapping("/v1/pharmacy/items/{id}/equivalents")
    @RequiresPharmacyMode(PharmacyMode.IN_HOUSE)
    @PreAuthorize("hasAuthority('pharmacy:dispense')")
    public java.util.List<DispenseDtos.Equivalent> equivalents(@PathVariable UUID id, @RequestParam(required = false) String drugMasterId) {
        return service.equivalents(id, drugMasterId);
    }

    @com.nabd.hms.shared.phiread.PhiRead("pharmacy_dispense")
    @GetMapping("/v1/pharmacy/dispenses/{id}")
    @RequiresPharmacyMode(PharmacyMode.EXTERNAL)
    @PreAuthorize("hasAuthority('pharmacy:view')")
    public DispenseDtos.View get(@PathVariable UUID id) {
        return service.get(id);
    }

    @GetMapping("/v1/patients/{id}/dispenses")
    @PreAuthorize("hasAnyAuthority('pharmacy:view', 'clinical:view')")
    public DispenseDtos.Page forPatient(@PathVariable UUID id, @RequestParam(required = false) String cursor,
                                        @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        DispenseDtos.Page page = service.forPatient(id, cursor, limit);
        phiReads.recordRead(id, "pharmacy_dispense_list", id); // the path names the patient, so an empty history is still a read of it
        return page;
    }
}

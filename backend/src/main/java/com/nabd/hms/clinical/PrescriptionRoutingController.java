package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.RxRoutingDtos;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** CLN-025: where a signed prescription is filled. */
@RestController
@RequestMapping("/v1/clinical/prescriptions/{queueEntryId}/routing")
public class PrescriptionRoutingController {

    private final PrescriptionRoutingService service;

    PrescriptionRoutingController(PrescriptionRoutingService service) {
        this.service = service;
    }

    /** 200 {choice, sections:{here, outside}}; 409 MODE_EXTERNAL; idempotent (the same choice again is a no-op). */
    @PutMapping
    @PreAuthorize("hasAnyAuthority('clinical:edit', 'pharmacy:edit')")
    public RxRoutingDtos.Response route(@CurrentStaff UUID staffId, @PathVariable UUID queueEntryId, @Valid @RequestBody RxRoutingDtos.Request req,
                                        HttpServletRequest http) {
        return service.route(staffId, RequestMeta.clientIp(http), queueEntryId, req.choice(), req.reason());
    }

    /** The recorded choice, the sections, and which pharmacy of another clinic dispensed it (PHL-034). Item ids and a pharmacy name only. */
    @GetMapping
    @ClinicalReadScope.NoPatientData
    @PreAuthorize("hasAnyAuthority('clinical:view', 'pharmacy:view')")
    public RxRoutingDtos.Response get(@PathVariable UUID queueEntryId) {
        return service.get(queueEntryId);
    }
}

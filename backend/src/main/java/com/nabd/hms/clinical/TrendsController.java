package com.nabd.hms.clinical;

import com.nabd.hms.shared.phiread.PhiRead;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/** CLN-046: BP, glucose and HbA1c trends of one patient. */
@RestController
@RequestMapping("/v1/clinical/patients")
public class TrendsController {

    private final TrendsService service;
    private final ClinicalReadScope scopes;

    TrendsController(TrendsService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @PhiRead("patient_trends")
    @GetMapping("/{patientId}/trends")
    @PreAuthorize("hasAuthority('clinical:view')")
    public TrendsService.Trends trends(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId,
                                       @RequestParam(required = false) String measures,
                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from) {
        scopes.requirePatient(scopes.resolve(jwt), patientId);
        return service.trends(jwt, patientId, measures, from);
    }
}
